package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyFacts;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyPackage;
import ink.tuanzi.neomacros.core.module.manifest.CategoryFolderMigrator;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParseException;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;
import ink.tuanzi.neomacros.core.runtime.ScriptContext;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Discovers, loads, unloads, and reloads the package folders directly below
 * the macros root, and drives their lifecycle hooks.
 *
 * <p><b>Discovery</b> gives every folder one of three outcomes. A current
 * package ({@code neomacro.json}, strict JSON) becomes a loadable entry. A
 * package that predates 0.9 — a {@code neomacro.yml} beside or instead of
 * the JSON, or old behavior fields inside the JSON — becomes a
 * <em>needs migration</em> entry: it is listed like any other, with the
 * facts its old manifest declared, but it is never loaded. Anything else
 * lands in {@link #errors()}.</p>
 *
 * <p><b>Loading</b> one entry opens a fresh engine session, imports the
 * entry (its top-level code runs and its top-level awaits settle), and
 * then follows the load protocol: an entry that still exports
 * {@code startup} or {@code dispose} is rejected and unloaded; every
 * exported lifecycle hook must be a function; {@code onInstall} or
 * {@code onUpdate} runs as a gate the host waits for; the version is
 * recorded; {@code onLoad} is notified without waiting. Afterwards the host
 * only calls the package's hooks at its lifecycle points — keys, events,
 * and timers are the package's own registrations.</p>
 *
 * <p>Every module lookup is keyed by the package id ({@code <author>.<name>}):
 * the loaded table, the enable filter, the load-error notifications, and the
 * manual load/unload/reload entry points all take a package id.</p>
 */
public final class ModuleManager implements AutoCloseable {

    /** Export names a package entry must not use: the pre-0.9 activation and cleanup hooks. */
    public static final List<String> RESERVED_EXPORTS = List.of("startup", "dispose");

    /** Shipped bound on the {@code onInstall} / {@code onUpdate} gates. */
    public static final Duration DEFAULT_GATE_TIMEOUT = Duration.ofSeconds(30);

    private final ScriptRuntime runtime;
    private final BindingRegistry bindings;
    private final PermissionViewResolver viewResolver;
    private final Path macrosRoot;
    private final Consumer<String> warn;
    // Concurrent maps: mutations serialize on one caller thread, but the
    // game main thread reads them between frames while that thread works.
    /**
     * Loaded modules keyed by package id, iterated in package id order:
     * phases load in that order and so do the session hooks.
     */
    private final Map<String, LoadedModule> loaded = new ConcurrentSkipListMap<>();
    private final Map<Path, Map<String, Long>> watchedFolders = new ConcurrentHashMap<>();
    /** Entries whose last load was rejected for a reserved export name, by package id. */
    private final Map<String, PackageCompat> loadCompat = new ConcurrentHashMap<>();
    private volatile ink.tuanzi.neomacros.core.event.EventCatalog eventCatalog;
    private volatile ink.tuanzi.neomacros.core.task.TaskRegistry taskRegistry;
    private volatile ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator.MigrationListener migrationListener;
    private volatile VersionTable versionTable;
    private volatile ink.tuanzi.neomacros.core.runtime.ServiceRegistry serviceRegistry;
    /** Consulted with the package id of a candidate entry. */
    private Predicate<String> autoloadFilter = id -> true;
    private volatile Duration gateTimeout = DEFAULT_GATE_TIMEOUT;
    private volatile Duration unloadTimeout = LoadedModule.DEFAULT_UNLOAD_TIMEOUT;
    private final List<Consumer<LoadedModule>> loadListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<LoadedModule>> unloadListeners = new CopyOnWriteArrayList<>();
    private final List<java.util.function.BiConsumer<String, ScriptError>> loadErrorListeners =
            new CopyOnWriteArrayList<>();
    private final List<java.util.function.BiConsumer<Path, List<String>>> folderChangeListeners =
            new CopyOnWriteArrayList<>();
    private final List<Consumer<Path>> folderRemovedListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<List<ScriptEntry>>> discoveryListeners = new CopyOnWriteArrayList<>();
    private volatile List<ScriptEntry> lastEntries = List.of();
    private volatile List<ScriptLoadError> lastErrors = List.of();
    private boolean watchScanInitialized;

    /** Creates the manager over one macros root with a fixed permission view. */
    public ModuleManager(ScriptRuntime runtime, BindingRegistry bindings, PermissionView permissions,
                         Path macrosRoot, Consumer<String> warn) {
        this(runtime, bindings,
                (name, declared) -> new PermissionViewResolver.ResolvedPermissions(permissions, null),
                macrosRoot, warn);
    }

    /**
     * Creates the manager with a per-package view resolver (the trust gate):
     * the resolver receives the package id and declared capabilities and
     * returns the binding view plus content hash for this load.
     */
    public ModuleManager(ScriptRuntime runtime, BindingRegistry bindings,
                         PermissionViewResolver viewResolver,
                         Path macrosRoot, Consumer<String> warn) {
        this.runtime = runtime;
        this.bindings = bindings;
        this.viewResolver = viewResolver;
        this.macrosRoot = macrosRoot;
        this.warn = warn;
    }

    /**
     * Sets the enable filter consulted by every automatic load path. The
     * predicate receives the package id of the candidate entry.
     */
    public ModuleManager withAutoloadFilter(Predicate<String> filter) {
        this.autoloadFilter = filter;
        return this;
    }

    /** Keeps the event catalog on hand for the surfaces that list what is subscribable. */
    public ModuleManager withEventCatalog(ink.tuanzi.neomacros.core.event.EventCatalog catalog) {
        this.eventCatalog = catalog;
        return this;
    }

    /** The installed event catalog, or null when none was installed. */
    public ink.tuanzi.neomacros.core.event.EventCatalog eventCatalog() {
        return eventCatalog;
    }

    /** Installs the task registry receiving one task per package activation. */
    public ModuleManager withTaskRegistry(ink.tuanzi.neomacros.core.task.TaskRegistry registry) {
        this.taskRegistry = registry;
        return this;
    }

    /**
     * Installs the version table driving the {@code onInstall} /
     * {@code onUpdate} gates. Without one no gate hook is called and no
     * version is recorded.
     */
    public ModuleManager withVersionTable(VersionTable table) {
        this.versionTable = table;
        return this;
    }

    /** Installs the service registry receiving every loaded {@code service} exporter. */
    public ModuleManager withServiceRegistry(ink.tuanzi.neomacros.core.runtime.ServiceRegistry registry) {
        this.serviceRegistry = registry;
        registry.loadedLookup(id -> loaded.containsKey(id));
        return this;
    }

    /** The installed version table, or null when none was installed. */
    public VersionTable versionTable() {
        return versionTable;
    }

    /** Bounds the {@code onInstall} / {@code onUpdate} gates (tests shorten it). */
    public ModuleManager withGateTimeout(Duration timeout) {
        this.gateTimeout = timeout;
        return this;
    }

    /** Bounds {@code onUnload} (tests shorten it). */
    public ModuleManager withUnloadTimeout(Duration timeout) {
        this.unloadTimeout = timeout;
        return this;
    }

    /** Installs the callback notified when a legacy folder is migrated to {@code package_id}. */
    public ModuleManager withMigrationListener(
            ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator.MigrationListener listener) {
        this.migrationListener = listener;
        return this;
    }

    /** Registers a listener invoked after a module finished loading. */
    public ModuleManager onLoad(Consumer<LoadedModule> listener) {
        loadListeners.add(listener);
        return this;
    }

    /** Registers a listener invoked before a module is torn down. */
    public ModuleManager onUnload(Consumer<LoadedModule> listener) {
        unloadListeners.add(listener);
        return this;
    }

    /**
     * Registers a listener invoked when a module fails to load, with the
     * package id and the structured error (source location included) — the
     * surfaces that show per-module error state subscribe here.
     */
    public ModuleManager onLoadError(java.util.function.BiConsumer<String, ScriptError> listener) {
        loadErrorListeners.add(listener);
        return this;
    }

    /**
     * Registers a listener invoked when files inside an already-watched
     * package folder changed on disk (edited, added, or removed — the forward-
     * slash paths relative to the folder). Newly created folders surface
     * through the load listeners; deleted folders through
     * {@link #onFolderRemoved} (plus unload for the loaded ones).
     */
    public ModuleManager onFolderChange(java.util.function.BiConsumer<Path, List<String>> listener) {
        folderChangeListeners.add(listener);
        return this;
    }

    /**
     * Registers a listener invoked when an already-watched package folder
     * disappeared from disk (deleted or renamed outside the panel).
     */
    public ModuleManager onFolderRemoved(Consumer<Path> listener) {
        folderRemovedListeners.add(listener);
        return this;
    }

    /**
     * Registers a listener invoked with the valid entries at the end of
     * every discovery (needs-migration entries included). The listener runs
     * on the calling thread and must not load or unload modules.
     */
    public ModuleManager onDiscovered(Consumer<List<ScriptEntry>> listener) {
        discoveryListeners.add(listener);
        return this;
    }

    /**
     * Scans the macros root one level deep and returns the valid entries
     * (folders sorted by name): current packages and needs-migration
     * packages alike. Legacy category directories from the two-level layout
     * are flattened first; folders rejected by migration, parse, or
     * validation land in {@link #errors()}. The package id is the uniqueness
     * key: two authors may ship packages that share a bare name.
     */
    public List<ScriptEntry> discover() {
        CategoryFolderMigrator.flattenIfNeeded(macrosRoot, warn);
        List<ScriptEntry> entries = new ArrayList<>();
        List<ScriptLoadError> errors = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<Path> folders = List.of();
        try (Stream<Path> files = Files.list(macrosRoot)) {
            folders = files.filter(Files::isDirectory)
                    .filter(p -> !CategoryFolderMigrator.isLegacyCategoryDir(p.getFileName().toString()))
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            warn.accept("script discovery failed: " + e.getMessage());
        }
        for (Path folder : folders) {
            Path effectiveFolder = folder;
            try {
                var migration = ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator
                        .migrateIfNeeded(folder, warn, migrationListener);
                effectiveFolder = migration.folder();
                ScriptEntry entry = inspect(effectiveFolder);
                if (!ids.add(entry.id())) {
                    errors.add(new ScriptLoadError(effectiveFolder,
                            "duplicate package_id '" + entry.id() + "' (already used by another folder)"));
                    continue;
                }
                entries.add(entry);
            } catch (ManifestParseException e) {
                errors.add(new ScriptLoadError(effectiveFolder, e.getMessage()));
            }
        }
        lastEntries = List.copyOf(entries);
        lastErrors = List.copyOf(errors);
        for (Consumer<List<ScriptEntry>> listener : discoveryListeners) {
            listener.accept(lastEntries);
        }
        return entries;
    }

    /**
     * Classifies one folder. A {@code neomacro.yml} marks a legacy package
     * whatever it contains (it wins over a JSON beside it, as the old
     * runtime resolved them). Otherwise the JSON must parse as strict JSON
     * first — a syntax error is an error, not a migration — and is a
     * legacy package when its top level carries an old behavior field.
     */
    private ScriptEntry inspect(Path folder) throws ManifestParseException {
        String folderName = folder.getFileName().toString();
        if (LegacyManifestParser.hasLegacyYaml(folder)) {
            LegacyPackage legacy = LegacyManifestParser.read(folder);
            return entry(folder, folderName, legacy.identity(), legacy.facts());
        }
        Path json = folder.resolve(ManifestParser.FILE_NAME);
        if (!Files.isRegularFile(json)) {
            throw new ManifestParseException(folderName + ": no " + ManifestParser.FILE_NAME + " found");
        }
        String text;
        try {
            text = Files.readString(json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ManifestParseException(ManifestParser.FILE_NAME
                    + ": cannot read manifest: " + e.getMessage(), e);
        }
        Map<String, Object> document = ManifestParser.readDocument(text, ManifestParser.FILE_NAME);
        if (LegacyManifestParser.hasLegacyFields(document)) {
            LegacyPackage legacy = LegacyManifestParser.parseText(text, ManifestParser.FILE_NAME);
            return entry(folder, folderName, legacy.identity(), legacy.facts());
        }
        return entry(folder, folderName, MacroManifest.from(document, ManifestParser.FILE_NAME, warn), null);
    }

    /** Validates the folder name against the package id and resolves the entry file. */
    private static ScriptEntry entry(Path folder, String folderName, MacroManifest manifest,
                                     LegacyFacts legacy) throws ManifestParseException {
        if (!folderName.equals(manifest.packageId())) {
            throw new ManifestParseException("folder name '" + folderName + "' does not match package_id '"
                    + manifest.packageId() + "' (rename folder to '" + manifest.packageId() + "')");
        }
        Path entryFile = resolveEntry(folder, manifest);
        if (entryFile == null) {
            throw new ManifestParseException("'" + manifest.packageId()
                    + "': no entry file (manifest 'main' or index.js)");
        }
        return new ScriptEntry(folder, manifest, legacy, entryFile);
    }

    /**
     * The entry module: the manifest {@code main} when it is declared (npm
     * semantics — it wins over a coexisting {@code index.js} and must
     * exist), else {@code index.js}.
     */
    private static Path resolveEntry(Path folder, MacroManifest manifest) throws ManifestParseException {
        String main = manifest.main();
        if (main.isEmpty()) {
            Path index = folder.resolve("index.js");
            return Files.isRegularFile(index) ? index : null;
        }
        Path target = folder.resolve(main).normalize();
        if (!target.startsWith(folder.normalize())) {
            throw new ManifestParseException("'" + manifest.packageId()
                    + "': manifest 'main' escapes the package folder: " + main);
        }
        return Files.isRegularFile(target) ? target : null;
    }

    /** The folders rejected by the most recent discovery, with reasons. */
    public List<ScriptLoadError> errors() {
        return lastErrors;
    }

    /** The valid entries (needs-migration ones included) from the most recent discovery. */
    public List<ScriptEntry> entries() {
        return lastEntries;
    }

    /**
     * The package's relation to the current model. Discovery tells a legacy
     * manifest; a current manifest whose entry was rejected for exporting
     * {@code startup} or {@code dispose} is remembered until it loads.
     */
    public PackageCompat compatOf(ScriptEntry entry) {
        PackageCompat recorded = loadCompat.get(entry.id());
        return recorded != null ? recorded : entry.compat();
    }

    /** Loads one discovered entry; returns the loaded module. */
    public synchronized LoadedModule load(ScriptEntry entry) throws ScriptError {
        return load(entry, "manual");
    }

    /** Loads one discovered entry, attributing the activation to {@code startedBy}. */    private LoadedModule load(ScriptEntry entry, String startedBy) throws ScriptError {
        // The package id is the runtime key everywhere, the context label
        // included: two authors may share a bare name, so every per-package
        // surface (console, network, memory, tasks) names the id.
        String id = entry.id();
        if (entry.needsMigration()) {
            throw new ScriptError("'" + id + "' needs migration before it can load: its manifest"
                    + " predates NeoMacros 0.9.0", null, null, null, null, ScriptError.NEEDS_MIGRATION);
        }
        ScriptContext context = runtime.createContext(id);
        LoadedModule module = new LoadedModule(entry, entry.entryFile(), context);
        module.unloadTimeout(unloadTimeout);
        module.unloadErrorSink(error -> warn.accept(error.getMessage()));
        module.warnSink(warn);
        // Attribution lives on the context loop thread for the module's whole
        // lifetime: event callbacks and async continuations run there long after
        // loading, and they all resolve their context through this marker. The
        // thread dies with the context, so the ThreadLocal clears itself.
        runOnLoop(context, () -> LoadTracker.begin(module));
        try {
            // The declared dependency closure becomes the session's import
            // mapping; a gap is a structured load failure (installing is the
            // marketplace's job).
            Map<String, ink.tuanzi.neomacros.core.runtime.ModulePackage> packages =
                    resolvePackages(entry);
            ScriptEngine.EngineSession session = runtime.engine()
                    .openSession(context, entry.folder(), packages);
            module.sessionInstalled(session);
            PermissionViewResolver.ResolvedPermissions resolved =
                    viewResolver.resolve(id, entry.manifest().permissions());
            module.permissions(resolved);
            session.installBindings(bindings.neoTree(resolved.view()));
            // The entry's top-level code runs here and its top-level awaits
            // settle before the import returns. Until it does, registrations
            // written in dependency sources are ignored (import is dormant).
            module.openEntryGate(packages.values());
            try {
                session.importModule(id, entry.entryFile());
            } finally {
                module.closeEntryGate();
            }
            rejectReservedExports(module, session);
            EnumSet<LifecycleHook> hooks = readHooks(module, session);
            // The hooks become the module's only once its load succeeded: a
            // package whose gate failed never ran, so it is not told to unload.
            passVersionGate(module, hooks);
            module.hooks(hooks);
            loaded.put(id, module);
            loadCompat.remove(id);
            if (taskRegistry != null) {
                module.taskId(taskRegistry.start(id, startedBy).taskId());
            }
            // A notification the host never waits for. The service registry
            // holds its settlement as the readiness signal of inbound calls.
            if (serviceRegistry != null) {
                serviceRegistry.register(module, notifyHook(module, LifecycleHook.ON_LOAD, null));
            } else {
                notifyHook(module, LifecycleHook.ON_LOAD, null);
            }
            for (Consumer<LoadedModule> listener : loadListeners) {
                listener.accept(module);
            }
            return module;
        } catch (RuntimeException e) {
            // Top-level side effects already happened: they go with the context.
            module.close();
            throw e instanceof ScriptError se ? se
                    : new ScriptError("module load failed: " + id, e, entry.entryFile().toString(), null, null);
        }
    }

    /**
     * The session's import mapping for one entry: its declared dependency
     * closure (local packages from the last discovery) as engine packages.
     * A missing, unmigrated, or out-of-range dependency is a structured
     * load failure.
     */
    private Map<String, ink.tuanzi.neomacros.core.runtime.ModulePackage> resolvePackages(
            ScriptEntry entry) {
        if (entry.manifest().dependencies().isEmpty()) {
            return Map.of();
        }
        Map<String, ScriptEntry> closure = DependencyResolver.closure(entry,
                id -> discover().stream().filter(e -> e.id().equals(id)).findFirst());
        Map<String, ink.tuanzi.neomacros.core.runtime.ModulePackage> packages =
                new LinkedHashMap<>();
        for (ScriptEntry dependency : closure.values()) {
            packages.put(dependency.id(), new ink.tuanzi.neomacros.core.runtime.ModulePackage(
                    dependency.id(), dependency.folder(),
                    dependency.manifest().exportsOrEmpty(), dependency.manifest().main()));
        }
        return packages;
    }

    /**
     * An entry that exports {@code startup} or {@code dispose} was written
     * for the old model. It is rejected whatever the type of that export —
     * the two names are simply reserved.
     */
    private void rejectReservedExports(LoadedModule module, ScriptEngine.EngineSession session)            throws ScriptError {
        for (String reserved : RESERVED_EXPORTS) {
            if (session.hasExport(reserved)) {
                loadCompat.put(module.id(), PackageCompat.LEGACY_STARTUP);
                throw new ScriptError("'" + module.id() + "' exports " + reserved + ": packages use"
                        + " lifecycle hooks (onLoad, onUnload) since NeoMacros 0.9.0 — migrate the package",
                        null, module.source().toString(), null, null, ScriptError.LEGACY_STARTUP);
            }
        }
    }

    /** The lifecycle hooks the entry exports; an exported non-function is a load error. */
    private EnumSet<LifecycleHook> readHooks(LoadedModule module, ScriptEngine.EngineSession session)
            throws ScriptError {
        EnumSet<LifecycleHook> hooks = EnumSet.noneOf(LifecycleHook.class);
        for (LifecycleHook hook : LifecycleHook.values()) {
            switch (session.exportKind(hook.export())) {
                case MISSING -> {
                }
                case FUNCTION -> hooks.add(hook);
                case VALUE -> throw new ScriptError("lifecycle hook '" + hook.export() + "' of '"
                        + module.id() + "' must be a function", null, module.source().toString(),
                        null, null);
            }
        }
        return hooks;
    }

    /**
     * The version gate: {@code onInstall} when no version of the package was
     * recorded, {@code onUpdate(previous)} when the recorded one differs
     * from the manifest. Both are awaited; a failure fails the load and
     * leaves the record untouched so the next load retries.
     */
    private void passVersionGate(LoadedModule module, Set<LifecycleHook> hooks) throws ScriptError {
        VersionTable table = versionTable;
        if (table == null) {
            return;
        }
        String id = module.id();
        String manifestVersion = module.entry().manifest().version();
        String recorded = table.recorded(id);
        if (recorded == null) {
            awaitGate(module, hooks, LifecycleHook.ON_INSTALL, null, "first install");
        } else if (!recorded.equals(manifestVersion)) {
            awaitGate(module, hooks, LifecycleHook.ON_UPDATE, recorded, "previous version " + recorded);
        }
        if (!manifestVersion.equals(recorded)) {
            table.record(id, manifestVersion);
        }
    }

    /** Runs one gate hook and waits for its promise, at most {@link #gateTimeout}. */
    private void awaitGate(LoadedModule module, Set<LifecycleHook> hooks, LifecycleHook hook,
                           Object argument, String detail) throws ScriptError {
        if (!hooks.contains(hook)) {
            return;
        }
        CompletableFuture<Boolean> call = module.session().invokeExportAwait(hook.export(), argument);
        boolean invoked;
        try {
            invoked = call.get(gateTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw gateError(module, hook, "did not settle within " + LoadedModule.describe(gateTimeout)
                    + " (" + detail + ")", null);
        } catch (ExecutionException e) {
            throw gateError(module, hook, "failed: " + messageOf(e.getCause()), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScriptError("interrupted while waiting for the lifecycle hook '"
                    + hook.export() + "' of '" + module.id() + "'", e);
        }
        if (!invoked) {
            throw gateError(module, hook, "is not a function", null);
        }
    }

    private ScriptError gateError(LoadedModule module, LifecycleHook hook, String what, Throwable cause) {
        return new ScriptError("lifecycle hook '" + hook.export() + "' of '" + module.id() + "' " + what
                + "; the package did not load and its version was not recorded",
                cause, module.source().toString(), null, null, ScriptError.HOOK_FAILED);
    }

    /**
     * Fires one notification hook ({@code onLoad}, the session hooks)
     * without waiting. A rejection is recorded as a runtime error of the
     * package; the package stays loaded.
     */
    private CompletableFuture<Boolean> notifyHook(LoadedModule module, LifecycleHook hook,
                                                  Object argument) {
        if (module.isClosed() || !module.hasHook(hook)) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return module.session().invokeExportAwait(hook.export(), argument).whenComplete((found, error) -> {
            // A module unloaded meanwhile takes its pending notification with it.
            if (error != null && !module.isClosed()) {
                runtime.reportScriptError(new ScriptError("lifecycle hook '" + hook.export() + "' of '"
                        + module.id() + "' failed: " + messageOf(error), error, module.source().toString(),
                        null, null, ScriptError.HOOK_FAILED));
            }
        });
    }

    private static String messageOf(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        return error.getMessage() == null ? error.toString() : error.getMessage();
    }

    /**
     * Fires one session notification ({@code onWorldJoin} /
     * {@code onWorldLeave}) on every loaded package that exports it. The
     * host calls it before the world phase loads or unloads, so only
     * packages that stay loaded across the switch receive it: a {@code
     * world} package is about to leave with the world and hears its
     * {@code onUnload} instead of {@code onWorldLeave}. The returned
     * future completes when every notified package has settled its hook.
     */
    public CompletableFuture<Void> fireSessionHook(LifecycleHook hook) {
        List<CompletableFuture<Boolean>> pending = new ArrayList<>();
        for (LoadedModule module : loaded()) {
            if (hook == LifecycleHook.ON_WORLD_LEAVE && module.meta().lifecycle() == ScriptMeta.Lifecycle.WORLD) {
                continue;
            }
            pending.add(notifyHook(module, hook, null));
        }
        return CompletableFuture.allOf(pending.toArray(new CompletableFuture[0]));
    }

    /** Loads every discovered, enabled package whose lifecycle matches the phase. */
    public synchronized List<LoadedModule> loadPhase(ScriptMeta.Lifecycle phase) {
        List<LoadedModule> result = new ArrayList<>();
        for (ScriptEntry entry : discover()) {
            String id = entry.id();
            if (loaded.containsKey(id) || !autoloadFilter.test(id) || entry.needsMigration()) {
                continue;
            }
            // Pre-filter by declared lifecycle: packages of other phases are
            // never loaded, so no phantom registration side effects.
            if (entry.meta().lifecycle() != phase) {
                continue;
            }
            try {
                result.add(load(entry, "lifecycle"));
            } catch (ScriptError e) {
                warn.accept("failed to load " + id + ": " + e.getMessage()
                        + (e.getSourceName() != null ? " (" + e.getSourceName() + ":" + e.getLine() + ")" : "")
                        + rootCauseText(e));
                notifyLoadError(id, e);
            }
        }
        return result;
    }

    /**
     * Manually loads the package with the given package id regardless of
     * lifecycle (explicit start). Refuses packages disabled in the
     * activation table and packages that need migration; returns empty when
     * no such package exists or it did not load.
     */
    public synchronized Optional<LoadedModule> loadById(String id) {
        if (loaded.containsKey(id)) {
            return Optional.of(loaded.get(id));
        }
        if (!autoloadFilter.test(id)) {
            warn.accept("cannot start '" + id + "': the package is deactivated");
            return Optional.empty();
        }
        Optional<ScriptEntry> entry = discover().stream()
                .filter(e -> e.id().equals(id))
                .findFirst();
        if (entry.isEmpty()) {
            return Optional.empty();
        }
        if (entry.get().needsMigration()) {
            warn.accept("cannot start '" + id + "': the package needs migration");
            return Optional.empty();
        }
        try {
            return Optional.of(load(entry.get()));
        } catch (ScriptError e) {
            warn.accept("failed to load " + id + ": " + e.getMessage() + rootCauseText(e));
            notifyLoadError(id, e);
            return Optional.empty();
        }
    }

    /** Notifies the load-error listeners with the package id of the failed module. */
    private void notifyLoadError(String id, ScriptError error) {
        for (var listener : loadErrorListeners) {
            listener.accept(id, error);
        }
    }

    /** Appends the deepest cause's class and message, when one exists. */
    private static String rootCauseText(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause == error ? "" : " | caused by " + cause.getClass().getSimpleName()
                + ": " + cause.getMessage();
    }

    /** Unloads one module by package id; no-op when absent. */
    public synchronized void unload(String id) {
        LoadedModule module = loaded.remove(id);
        if (module != null) {
            if (serviceRegistry != null) {
                serviceRegistry.unregister(id);
            }
            for (Consumer<LoadedModule> listener : unloadListeners) {
                listener.accept(module);
            }
            if (taskRegistry != null && module.taskId() != 0) {
                taskRegistry.stop(module.taskId());
            }
            module.close();
        }
    }

    /** Unloads every module whose lifecycle matches the phase. */
    public synchronized void unloadPhase(ScriptMeta.Lifecycle phase) {
        for (String id : List.copyOf(loaded.keySet())) {
            LoadedModule module = loaded.get(id);
            if (module.meta().lifecycle() == phase) {
                unload(id);
            }
        }
    }

    /** Unloads every loaded module, whatever its lifecycle (the game is quitting). */
    public synchronized void unloadAll() {
        for (String id : List.copyOf(loaded.keySet())) {
            unload(id);
        }
    }

    /** Unloads everything and reloads the automatic phases from a fresh discovery. */
    public synchronized void reloadAll() {
        unloadAll();
        runtime.engine().clearModuleCache();
        invalidateDevToolsSession();
        loadPhase(ScriptMeta.Lifecycle.ALWAYS);
        loadPhase(ScriptMeta.Lifecycle.WORLD);
    }

    /** Reloads one package by id from its current folder. */
    public synchronized void reload(String id) {
        Optional<ScriptEntry> entry = discover().stream()
                .filter(e -> e.id().equals(id))
                .findFirst();
        if (entry.isEmpty()) {
            warn.accept("cannot reload unknown package: " + id);
            return;
        }
        unload(id);
        runtime.engine().clearModuleCache();
        invalidateDevToolsSession();
        try {
            load(entry.get(), "reload");
        } catch (ScriptError e) {
            warn.accept("failed to reload " + id + ": " + e.getMessage());
            notifyLoadError(id, e);
        }
    }

    /** All currently loaded modules, in package id order. */
    public Collection<LoadedModule> loaded() {
        return List.copyOf(loaded.values());
    }

    /** The loaded module with the given package id. */
    public Optional<LoadedModule> loaded(String id) {
        return Optional.ofNullable(loaded.get(id));
    }

    // ---- DevTools console session -----------------------------------------

    private static final String DEVTOOLS_CONTEXT = "devtools";
    private ScriptContext devToolsContext;
    private ScriptEngine.EngineSession devToolsSession;

    /**
     * The DevTools console (REPL) session: one persistent engine session on
     * its own {@code devtools} context loop, opened lazily on first use and
     * bound with the full binding surface (a paired editor device already
     * has the power to write arbitrary package code through the file API, so
     * evaluation grants it nothing new). Reloads invalidate it, so freshly
     * reloaded module code is visible to later imports and REPL globals
     * reset with the modules they may reference.
     */
    public synchronized ScriptEngine.EngineSession devToolsSession() throws ScriptError {
        if (devToolsSession != null) {
            return devToolsSession;
        }
        ScriptContext context = runtime.createContext(DEVTOOLS_CONTEXT);
        ScriptEngine.EngineSession session = runtime.engine().openSession(context, macrosRoot);
        try {
            session.installBindings(bindings.neoTree(
                    viewResolver.resolve(DEVTOOLS_CONTEXT, List.of()).view()));
        } catch (RuntimeException e) {
            try {
                session.close();
            } catch (Exception closeFailure) {
                // best effort: the primary failure is what we report
            }
            context.close();
            throw e instanceof ScriptError se ? se : new ScriptError("devtools session init failed", e);
        }
        this.devToolsContext = context;
        this.devToolsSession = session;
        return session;
    }

    /** The DevTools REPL session's context, when the session is open. */
    public synchronized Optional<ScriptContext> devToolsContext() {
        return Optional.ofNullable(devToolsContext);
    }

    /** Drops the DevTools console session (the next evaluation reopens it fresh). */
    public synchronized void invalidateDevToolsSession() {
        ScriptEngine.EngineSession session = devToolsSession;
        this.devToolsSession = null;
        ScriptContext context = devToolsContext;
        this.devToolsContext = null;
        if (session != null) {
            try {
                session.close();
            } catch (Exception e) {
                // the context loop may already be gone; nothing to salvage
                warn.accept("closing the devtools session failed: " + e.getMessage());
            }
        }
        if (context != null) {
            context.close();
        }
    }

    /** Unloads every module and drops the DevTools session. */
    @Override
    public synchronized void close() {
        unloadAll();
        invalidateDevToolsSession();
    }

    /** Runs one task on the context loop and blocks until it completed. */
    private static void runOnLoop(ScriptContext context, Runnable task) {
        var done = new CompletableFuture<Void>();
        context.loop().execute(() -> {
            try {
                task.run();
            } finally {
                done.complete(null);
            }
        });
        try {
            done.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException ignored) {
            // the loop is shutting down or the task failed; attribution ends here
        }
    }

    /**
     * One watch scan: loads newly discovered packages, reloads changed ones,
     * and unloads deleted ones. Callers drive the cadence (a tick sink or a
     * scheduler); scan state is kept across calls so the first scan only
     * registers what it saw.
     */
    public synchronized void checkForChanges() {
        List<ScriptEntry> entries = discover();
        var seen = new HashSet<Path>();
        for (ScriptEntry entry : entries) {
            String id = entry.id();
            seen.add(entry.folder());
            Map<String, Long> fingerprint = fingerprint(entry.folder());
            Map<String, Long> known = watchedFolders.get(entry.folder());
            if (known == null) {
                watchedFolders.put(entry.folder(), fingerprint);
                if (watchScanInitialized && !loaded.containsKey(id)
                        && autoloadFilter.test(id)) {
                    loadNew(entry, "autostart");
                }
            } else if (!known.equals(fingerprint)) {
                watchedFolders.put(entry.folder(), fingerprint);
                notifyFolderChange(entry.folder(), changedFiles(known, fingerprint));
                if (loaded.containsKey(id)) {
                    reload(id);
                } else if (autoloadFilter.test(id)) {
                    // The folder was known but not loadable before (e.g. the
                    // manifest was just fixed, or a legacy package was just
                    // migrated); pick it up now.
                    loadNew(entry, "autostart");
                }
            }
        }
        for (Path folder : List.copyOf(watchedFolders.keySet())) {
            if (!seen.contains(folder)) {
                watchedFolders.remove(folder);
                for (String id : List.copyOf(loaded.keySet())) {
                    if (loaded.get(id).entry().folder().equals(folder)) {
                        unload(id);
                    }
                }
                forgetRemoved(folder, folder.getParent() == null ? "" : folder.getFileName().toString());
                for (Consumer<Path> listener : folderRemovedListeners) {
                    listener.accept(folder);
                }
            }
        }
        watchScanInitialized = true;
    }

    /** Loads a package the scan picked up; a legacy package waits for its migration. */
    private void loadNew(ScriptEntry entry, String startedBy) {
        String id = entry.id();
        if (entry.needsMigration()) {
            return;
        }
        try {
            load(entry, startedBy);
        } catch (ScriptError e) {
            warn.accept("failed to load " + id + ": " + e.getMessage());
            notifyLoadError(id, e);
        }
    }

    /** A package folder that vanished takes its recorded version with it. */
    private void forgetRemoved(Path folder, String folderName) {
        VersionTable table = versionTable;
        if (table == null) {
            return;
        }
        for (ScriptEntry entry : lastEntries) {
            if (entry.folder().equals(folder)) {
                table.forget(entry.id());
            }
        }
        if (MacroManifest.isValidPackageId(folderName)) {
            table.forget(folderName);
        }
        loadCompat.remove(folderName);
    }

    /** Notifies the folder-change listeners with the files that differ. */
    private void notifyFolderChange(Path folder, List<String> changedFiles) {
        if (!folderChangeListeners.isEmpty()) {
            for (var listener : folderChangeListeners) {
                listener.accept(folder, changedFiles);
            }
        }
    }

    /** The relative paths whose mtime differs or that were added or removed. */
    private static List<String> changedFiles(Map<String, Long> known, Map<String, Long> fingerprint) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Long> file : fingerprint.entrySet()) {
            if (!file.getValue().equals(known.get(file.getKey()))) {
                changed.add(file.getKey());
            }
        }
        for (String removed : known.keySet()) {
            if (!fingerprint.containsKey(removed)) {
                changed.add(removed);
            }
        }
        return changed;
    }

    /**
     * A change signature of one package folder: every entry's (files and
     * directories) relative path (forward slashes) and modification time,
     * so edits, additions, renames, deletions, and empty-directory changes
     * inside the folder all register.
     */
    private Map<String, Long> fingerprint(Path folder) {
        Map<String, Long> files = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(folder)) {
            for (Path entry : walk.filter(p -> !p.equals(folder)).toList()) {
                files.put(folder.relativize(entry).toString().replace('\\', '/'),
                        Files.getLastModifiedTime(entry).toMillis());
            }
        } catch (IOException e) {
            // unreadable folder: a stable sentinel (mtime can never be -1) so
            // repeated failures compare equal and do not re-trigger reloads
            files.put("!unreadable", -1L);
        }
        return files;
    }
}
