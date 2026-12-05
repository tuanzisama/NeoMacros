package ink.tuanzi.neomacros.fabric.web;

import ink.tuanzi.neomacros.core.api.KeybindRegistryStore;
import ink.tuanzi.neomacros.core.config.ConfigManager;
import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.module.ActivationTable;
import ink.tuanzi.neomacros.core.module.ConfigVersionTable;
import ink.tuanzi.neomacros.core.module.LifecycleHook;
import ink.tuanzi.neomacros.core.module.LoadedModule;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.module.PackageCompat;
import ink.tuanzi.neomacros.core.module.RuntimeRegistry;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyFacts;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyPackage;
import ink.tuanzi.neomacros.core.module.legacy.LegacyMigrator;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.thread.MainThreadScheduler;
import ink.tuanzi.neomacros.fabric.web.auth.Nm1Verifier;
import ink.tuanzi.neomacros.fabric.web.http.ApiError;
import ink.tuanzi.neomacros.fabric.web.json.Jsons;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import ink.tuanzi.neomacros.fabric.web.v1.DependencyView;
import ink.tuanzi.neomacros.fabric.web.v1.EventSubscriptionView;
import ink.tuanzi.neomacros.fabric.web.v1.FilesResponse;
import ink.tuanzi.neomacros.fabric.web.v1.KeybindingView;
import ink.tuanzi.neomacros.fabric.web.v1.KeybindsResponse;
import ink.tuanzi.neomacros.fabric.web.v1.LocatedError;
import ink.tuanzi.neomacros.fabric.web.v1.MacroCompat;
import ink.tuanzi.neomacros.fabric.web.v1.MacroLifecycle;
import ink.tuanzi.neomacros.fabric.web.v1.MacroView;
import ink.tuanzi.neomacros.fabric.web.v1.Meta;
import ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan;
import ink.tuanzi.neomacros.fabric.web.v1.MigrationResult;
import ink.tuanzi.neomacros.fabric.web.v1.RuntimePackage;
import ink.tuanzi.neomacros.fabric.web.v1.ServerInfo;
import ink.tuanzi.neomacros.fabric.web.v1.StateSnapshot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The fabric-side {@link PanelBackend}: builds the state snapshot, runs
 * macro actions, and serves the file editor API over the module manager,
 * core options, and the macros root. Mutation methods run on the shared
 * module worker (the {@link GameRunner} call with its five-second budget),
 * serializing with every other module operation and keeping the game main
 * thread free; {@link #readFile} is pure file IO and safe on any thread.
 * Load and runtime script errors are tracked per module so the panel's
 * {@code error} field stays current, and state changes are broadcast to
 * connected panels through {@link PanelEvents}.
 */
public final class WebRuntime implements PanelBackend, GameRunner,
        ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.HostBridge {

    /** The write whitelist: text formats the editor may create or change. */
    private static final Set<String> WRITE_EXTENSIONS =
            Set.of("js", "mjs", "cjs", "yml", "yaml", "json", "md", "txt");

    /** The largest file a read serves (planted huge files must not OOM). */
    private static final long READ_CAP_BYTES = 4L * 1024 * 1024;

    /** The author/name slug rule for the scaffold endpoint. */
    private static final Pattern NAME_PATTERN =
            ink.tuanzi.neomacros.core.module.manifest.MacroManifest.SLUG_PATTERN;

    /** The manifest file that always heads the folder listing. */
    private static final String MANIFEST_FILE = ManifestParser.FILE_NAME;

    /** The pre-0.9 manifest: protected like the manifest until the package is migrated. */
    private static final String LEGACY_MANIFEST_FILE = ManifestParser.LEGACY_FILE_NAME;

    /** The folder (below the config directory) the pre-migration originals are kept in. */
    private static final String MIGRATION_BACKUP_DIR = "migration-backup";

    /** File-system-safe timestamp of one backup folder. */
    private static final DateTimeFormatter BACKUP_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final ModuleManager modules;
    private final CoreOptions options;
    private final ConfigManager configManager;
    private final Path macrosDir;
    private final MainThreadScheduler mainThread;
    private final PanelEvents events;
    private final String modVersion;
    private final String gameVersion;
    private final ink.tuanzi.neomacros.core.task.TaskRegistry tasks;
    /** Which packages the host may load on its own, and why one is off. */
    private final ActivationTable activation;
    /** The last successfully loaded version of each package (drives onInstall / onUpdate). */
    private final ConfigVersionTable versions;
    /** Every key binding packages registered, remembered across sessions. */
    private final KeybindRegistryStore keybindRegistry;
    /** What the loaded packages registered right now. */
    private final RuntimeRegistry runtimeRegistry;
    private volatile ink.tuanzi.neomacros.core.runtime.ServiceRegistry serviceRegistry;
    /** The key the vanilla controls menu currently holds for a mapping name; null when it cannot be read. */
    private final Function<String, String> vanillaKey;
    /** Where the migration keeps the originals of a package it rewrites. */
    private final Path migrationBackupRoot;
    private final Map<String, LocatedError> lastErrors = new ConcurrentHashMap<>();
    private volatile Supplier<ServerInfo> serverInfo = () -> new ServerInfo(0, 0, "loopback");
    private volatile ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplaceService;
    private final ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter;
    /** Folders whose watch-scan changes are panel-caused (echo suppression). */
    private final Set<Path> suppressDiskEvents = new HashSet<>();

    /**
     * Creates the backend over the live module manager and options, with a
     * keybind registry that is not persisted and no vanilla key lookup
     * (tests and harnesses without a controls menu).
     */
    public WebRuntime(ModuleManager modules, CoreOptions options, ConfigManager configManager,
                      Path macrosDir, MainThreadScheduler mainThread, PanelEvents events,
                      String modVersion, String gameVersion,
                      ink.tuanzi.neomacros.core.task.TaskRegistry tasks) {
        this(modules, options, configManager, macrosDir, mainThread, events, modVersion, gameVersion,
                tasks, KeybindRegistryStore.inMemory(), name -> null,
                macrosDir.toAbsolutePath().normalize().resolveSibling(MIGRATION_BACKUP_DIR));
    }

    /**
     * Creates the backend over the live module manager and options.
     *
     * @param keybindRegistry     the persisted keybind registry
     * @param vanillaKey          reads the key a vanilla mapping name is currently
     *                            on (the migration writes the key the player
     *                            actually used); null when it cannot be read
     * @param migrationBackupRoot where the originals of a migrated package go
     */
    public WebRuntime(ModuleManager modules, CoreOptions options, ConfigManager configManager,
                      Path macrosDir, MainThreadScheduler mainThread, PanelEvents events,
                      String modVersion, String gameVersion,
                      ink.tuanzi.neomacros.core.task.TaskRegistry tasks,
                      KeybindRegistryStore keybindRegistry,
                      Function<String, String> vanillaKey,
                      Path migrationBackupRoot) {
        this.modules = modules;
        this.options = options;
        this.configManager = configManager;
        this.macrosDir = macrosDir;
        this.mainThread = mainThread;
        this.events = events;
        this.modVersion = modVersion;
        this.gameVersion = gameVersion;
        this.tasks = tasks;
        this.keybindRegistry = keybindRegistry;
        this.vanillaKey = vanillaKey;
        this.migrationBackupRoot = migrationBackupRoot;
        Runnable persist = () -> {
            if (configManager != null) {
                configManager.save();
            }
        };
        this.activation = new ActivationTable(options, persist);
        this.versions = new ConfigVersionTable(options, persist);
        this.runtimeRegistry = new RuntimeRegistry(modules, keybindRegistry);
        this.memoryCenter = new ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter(
                modules, tasks, options);
        // Task feed: every registry change broadcasts to the panel (the
        // events module is no-op while the web service is stopped).
        if (tasks != null) {
            tasks.onTaskEvent((event, snapshot) -> events.broadcast("task:state",
                    Jsons.stringify(ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(snapshot))));
        }
        // A watched folder deleted outside the panel: the panel needs the
        // structural signal or its macro list keeps a ghost entry.
        modules.onFolderRemoved(folder -> {
            if (!suppressDiskEvents.contains(folder)) {
                announceStructureChange();
            }
        });
    }

    /** Wires the server-status source once the service exists. */
    public void serverInfo(Supplier<ServerInfo> serverInfo) {
        this.serverInfo = serverInfo;
    }

    /** Wires the marketplace service so macro deletes keep the install records in sync. */
    public void marketplace(ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplace) {
        this.marketplaceService = marketplace;
    }

    /** The memory sampler the web service starts/stops with itself. */
    public ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter() {
        return memoryCenter;
    }

    /** Tracks one module load failure by package id (the panel's error field). */
    public void recordLoadError(String id, ScriptError error) {
        lastErrors.put(id, toLocatedError(error));
    }

    /** Clears a module's error (by package id) after a successful (re)load. */
    public void clearError(String id) {
        lastErrors.remove(id);
    }

    /** Tracks one runtime script error by its source folder. */
    public void recordRuntimeError(Throwable error) {
        if (!(error instanceof ScriptError scriptError) || scriptError.getSourceName() == null) {
            return;
        }
        Path source = Path.of(scriptError.getSourceName());
        Optional<ScriptEntry> owner = modules.discover().stream()
                .filter(entry -> source.normalize().startsWith(entry.folder().normalize()))
                .findFirst();
        owner.ifPresent(entry -> lastErrors.put(entry.id(), toLocatedError(scriptError)));
    }

    /** Load/unload/error notifications for the panel broadcast. */
    public void moduleLoaded(LoadedModule module) {
        clearError(module.id());
        broadcastState(module.entry());
    }

    /** Records a load failure (by package id) and notifies the panel. */
    public void moduleLoadError(String id, ScriptError error) {
        recordLoadError(id, error);
        modules.entries().stream()
                .filter(entry -> entry.id().equals(id))
                .findFirst()
                .ifPresent(this::broadcastState);
    }

    /**
     * Notifies the panel that files or directories inside one macro folder
     * changed on disk. Writes made through the panel itself are suppressed
     * here and announced by {@link #writeFile} with {@code by:"web"}
     * instead. Every batch also carries one structural {@code
     * macros:changed} signal so the panel re-syncs its lists and trees.
     */
    public void folderChanged(Path folder, List<String> files) {
        if (suppressDiskEvents.contains(folder)) {
            return;
        }
        String prefix = relativePath(folder);
        for (String file : files) {
            events.broadcast("file:changed", Jsons.stringify(new FileChanged(
                    prefix.isEmpty() ? file : prefix + "/" + file, "disk")));
        }
        reloadDependentsOf(folder);
        announceStructureChange();
    }

    /**
     * A saved library never reloads itself (it does not run on its own); the
     * loaded packages whose dependency closure contains the changed package
     * reload so running scripts pick up the new code. Closures are computed
     * with the core resolver per loaded package; a package whose closure is
     * currently unresolved (a missing dependency) cannot name the change and
     * keeps its load error instead.
     */
    private void reloadDependentsOf(Path folder) {
        ownerOf(folder).ifPresent(changed -> {
            String packageId = changed.packageId();
            for (ScriptEntry entry : modules.discover()) {
                if (entry.packageId().equals(packageId) || modules.loaded(entry.id()).isEmpty()) {
                    continue;
                }
                boolean depends;
                try {
                    depends = ink.tuanzi.neomacros.core.module.DependencyResolver
                            .closure(entry, id -> modules.discover().stream()
                                    .filter(candidate -> candidate.packageId().equals(id))
                                    .findFirst())
                            .containsKey(packageId);
                } catch (ScriptError e) {
                    continue;
                }
                if (depends) {
                    modules.reload(entry.id());
                    broadcastState(entry);
                }
            }
        });
    }

    /**
     * One lightweight structural-change signal: the panel responds with a
     * full state re-sync (debounced), which covers macros appearing or
     * disappearing, folder trees changing, and manifest edits.
     */
    private void announceStructureChange() {
        events.broadcast("macros:changed", "{\"reason\":\"disk\"}");
    }

    /** Notifies the panel that one module stopped running. */
    public void moduleUnloaded(LoadedModule module) {
        broadcastState(module.entry());
    }

    private LocatedError toLocatedError(ScriptError error) {
        String script = relativize(error.getSourceName());
        return new LocatedError(script, error.getLine(), error.getColumn(), error.getMessage());
    }

    /** A macros-root-relative forward-slash path, or the raw text when outside. */
    private String relativize(String sourceName) {
        if (sourceName == null) {
            return "";
        }
        try {
            Path source = Path.of(sourceName).toAbsolutePath().normalize();
            return macrosDir.toAbsolutePath().relativize(source)
                    .toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return sourceName;
        }
    }

    @Override
    public Meta meta() {
        return new Meta(List.of(1), Meta.CONTRACT, modVersion, gameVersion, channelName());
    }

    /** The build channel (release|dev|canary|local), derived from the stamped version. */
    private String channelName() {
        ink.tuanzi.neomacros.core.update.ChannelVersions.Version version =
                ink.tuanzi.neomacros.core.update.ChannelVersions.parse(modVersion);
        return version == null ? "unknown"
                : version.channel().name().toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public StateSnapshot snapshot() {
        List<MacroView> macros = new ArrayList<>();
        for (ScriptEntry entry : modules.discover()) {
            macros.add(view(entry));
        }
        return new StateSnapshot(macros, serverInfo.get(), macrosRootPath());
    }

    /** The macros root as an absolute machine path (real when it exists). */
    private String macrosRootPath() {
        Path root = macrosDir.toAbsolutePath().normalize();
        Path real = realPath(root);
        return (real == null ? root : real).toString();
    }

    @Override
    public MacroView macroAction(String id, String action) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        String key = entry.id();
        // Stopping, and the file API below, stay open for a package that
        // waits for its migration: the migration itself writes through them.
        boolean loads = switch (action) {
            case "enable", "start", "reload" -> true;
            default -> false;
        };
        if (loads && entry.needsMigration()) {
            throw needsMigration(key);
        }
        switch (action) {
            case "enable" -> {
                activation.activate(key);
                if (modules.loaded(key).isEmpty()) {
                    modules.loadById(key);
                }
            }
            case "disable" -> {
                activation.deactivate(key, ActivationTable.USER);
                modules.unload(key);
            }
            case "start" -> {
                if (modules.loaded(key).isEmpty() && modules.loadById(key).isEmpty()) {
                    throw ApiError.conflict(
                            "cannot start '" + key + "': it is disabled or failed to load");
                }
            }
            case "stop" -> {
                if (modules.loaded(key).isEmpty()) {
                    throw ApiError.conflict("'" + key + "' is not running");
                }
                modules.unload(key);
            }
            case "reload" -> modules.reload(key);
            default -> throw ApiError.notFound("unknown action: " + action);
        }
        broadcastState(entry);
        return view(entry);
    }

    /** The 409 a load action on a package that waits for its migration answers. */
    private static ApiError needsMigration(String id) {
        return new ApiError(409, "needs_migration", "'" + id + "' predates the package model and"
                + " was not loaded: migrate it first (GET /api/v1/macros/" + id + "/migration)");
    }

    @Override
    public RuntimePackage runtimePackage(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        return runtimeRegistry.packageState(entry.id()).map(WebRuntime::toRuntimePackage)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
    }

    @Override
    public KeybindsResponse keybinds() {
        return new KeybindsResponse(runtimeRegistry.keybindings().stream()
                .map(WebRuntime::toKeybindingView).toList());
    }

    @Override
    public ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse runtimeServices() {
        var registry = serviceRegistry();
        List<ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse.RuntimeServiceView> services =
                new ArrayList<>();
        if (registry != null) {
            for (ink.tuanzi.neomacros.core.runtime.ServiceRegistry.ServiceState state
                    : registry.list()) {
                services.add(new ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse
                        .RuntimeServiceView(state.id(), state.methods(), state.calls()));
            }
        }
        return new ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse(
                List.copyOf(services));
    }

    /** The service channel's registry, or null before the fabric bootstrap wires it. */
    public ink.tuanzi.neomacros.core.runtime.ServiceRegistry serviceRegistry() {
        return serviceRegistry;
    }

    /** Wires the service registry (fabric bootstrap). */
    public void serviceRegistry(ink.tuanzi.neomacros.core.runtime.ServiceRegistry registry) {
        this.serviceRegistry = registry;
    }

    @Override
    public ink.tuanzi.neomacros.fabric.web.v1.TasksResponse tasks() {
        if (tasks == null) {
            return new ink.tuanzi.neomacros.fabric.web.v1.TasksResponse(java.util.List.of(),
                    java.util.List.of());
        }
        return new ink.tuanzi.neomacros.fabric.web.v1.TasksResponse(
                tasks.activeTasks().stream()
                        .map(t -> ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(
                                ink.tuanzi.neomacros.core.task.ScriptTask.Snapshot.of(t)))
                        .toList(),
                tasks.historyTasks().stream()
                        .map(t -> ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(
                                ink.tuanzi.neomacros.core.task.ScriptTask.Snapshot.of(t)))
                        .toList());
    }

    @Override
    public void stopTask(long taskId) {
        if (tasks == null) {
            throw ApiError.notFound("unknown task: " + taskId);
        }
        var task = tasks.task(taskId)
                .orElseThrow(() -> ApiError.notFound("unknown task: " + taskId));
        if (task.status() == ink.tuanzi.neomacros.core.task.ScriptTask.Status.STOPPED) {
            throw ApiError.conflict("task " + taskId + " is already stopped");
        }
        modules.unload(task.packageId());
    }

    @Override
    public void restartTask(long taskId) {
        if (tasks == null) {
            throw ApiError.notFound("unknown task: " + taskId);
        }
        var task = tasks.task(taskId)
                .orElseThrow(() -> ApiError.notFound("unknown task: " + taskId));
        String packageId = task.packageId();
        ScriptEntry entry = modules.discover().stream()
                .filter(e -> e.id().equals(packageId))
                .findFirst()
                .orElseThrow(() -> ApiError.conflict(
                        "cannot restart '" + packageId + "': macro no longer exists"));
        modules.reload(packageId);
        broadcastState(entry);
        if (modules.loaded(packageId).isEmpty()) {
            LocatedError err = lastErrors.get(packageId);
            String reason = err != null && err.message() != null && !err.message().isBlank()
                    ? err.message() : "failed to load";
            throw ApiError.conflict("cannot restart '" + packageId + "': " + reason);
        }
    }

    @Override
    public ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse eventCatalog() {
        var catalog = modules.eventCatalog();
        if (catalog == null) {
            return new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse(List.of());
        }
        return new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse(
                catalog.all().stream()
                        .map(d -> new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse
                                .Entry(d.name(), d.cancellable(),
                                        d.direction().name().toLowerCase(),
                                        d.mutable()))
                        .toList());
    }

    /** The pseudo macro name the shared devtools session reports. */
    private static final String DEVTOOLS_TARGET = "devtools";

    @Override
    public EvalExecution evaluateConsole(String target, String expression) {
        try {
            if (DEVTOOLS_TARGET.equals(target)) {
                return new EvalExecution(DEVTOOLS_TARGET,
                        modules.devToolsSession().eval(expression));
            }
            LoadedModule module = modules.loaded(target)
                    .orElseThrow(() -> ApiError.notFound("the macro '" + target + "' is not loaded"));
            return new EvalExecution(module.id(), module.evaluate(expression));
        } catch (ink.tuanzi.neomacros.core.runtime.EvalTimeoutError e) {
            throw new ApiError(504, "eval_timeout", e.getMessage());
        } catch (ScriptError e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "eval failed: " + e.getMessage());
        }
    }

    @Override
    public FileContent readFile(String path) {
        Path target = resolveSandbox(path);
        if (!Files.isRegularFile(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        try {
            if (Files.size(target) > READ_CAP_BYTES) {
                throw new ApiError(413, ApiError.INVALID_REQUEST,
                        "the file exceeds the read cap of 4 MiB");
            }
            byte[] bytes = Files.readAllBytes(target);
            return new FileContent(bytes, Nm1Verifier.bodyHash(bytes));
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot read the file: " + e.getMessage());
        }
    }

    @Override
    public FilesResponse listFiles(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        Path realRoot = realPath(root);
        Path realFolder = realPath(folder);
        if (realRoot == null || realFolder == null || !realFolder.startsWith(realRoot)) {
            throw ApiError.forbidden("refusing to list outside the macros root");
        }
        List<String> files = new ArrayList<>();
        List<String> dirs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(folder)) {
            // No-follow: an outward symlink is neither listed as a file nor
            // as a directory (reading through it is a 403 anyway, so the
            // listing must not advertise it).
            walk.filter(node -> !node.equals(folder)).forEach(node -> {
                String relative = folder.relativize(node).toString().replace('\\', '/');
                if (Files.isDirectory(node, LinkOption.NOFOLLOW_LINKS)) {
                    dirs.add(relative);
                } else if (Files.isRegularFile(node, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(relative);
                }
            });
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot list the macro folder: " + e.getMessage());
        }
        // The manifest heads the list, the pre-0.9 one too until it is migrated.
        files.sort(Comparator.comparing((String file) -> !isManifestName(file))
                .thenComparing(Comparator.naturalOrder()));
        dirs.sort(Comparator.naturalOrder());
        return new FilesResponse(List.copyOf(files), List.copyOf(dirs));
    }

    private static boolean isManifestName(String fileName) {
        return MANIFEST_FILE.equals(fileName) || LEGACY_MANIFEST_FILE.equals(fileName);
    }

    @Override
    public void deleteFile(String path) {
        Path target = resolveSandbox(path);
        if (!Files.exists(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        ScriptEntry owner = ownedEntry(target);
        Path folder = owner.folder().toAbsolutePath().normalize();
        Path normalized = target.normalize();
        if (normalized.equals(folder)) {
            throw ApiError.forbidden(
                    "refusing to delete a macro folder (use the macro endpoint)");
        }
        rejectManifestPath(normalized, folder, "delete");
        deleteTree(target);
        hotReload(owner);
        events.broadcast("file:changed",
                Jsons.stringify(new FileChanged(relativePath(target), "web")));
    }

    @Override
    public void moveFile(String from, String to) {
        Path source = resolveSandbox(from);
        Path target = resolveSandbox(to);
        rejectWhitespace(to);
        ScriptEntry owner = ownedEntry(source);
        ScriptEntry targetOwner = ownedEntry(target);
        if (!targetOwner.id().equals(owner.id())) {
            throw ApiError.forbidden("refusing to move across macro folders");
        }
        if (!Files.exists(source)) {
            throw ApiError.notFound("no such file: " + from);
        }
        if (Files.exists(target)) {
            throw ApiError.conflict("target already exists: " + to);
        }
        Path folder = owner.folder().toAbsolutePath().normalize();
        Path sourceNorm = source.normalize();
        Path targetNorm = target.normalize();
        if (sourceNorm.equals(folder)) {
            throw ApiError.forbidden("refusing to move a macro folder");
        }
        rejectManifestPath(sourceNorm, folder, "move");
        rejectManifestPath(targetNorm, folder, "move");
        if (Files.isRegularFile(source)) {
            if (!WRITE_EXTENSIONS.contains(extensionOf(target.getFileName().toString()))) {
                throw ApiError.unprocessable(
                        "the file extension must be one of " + WRITE_EXTENSIONS);
            }
        } else if (targetNorm.startsWith(sourceNorm)) {
            throw ApiError.unprocessable("cannot move a directory into itself");
        }
        try {
            Path parent = target.getParent();
            if (Files.isRegularFile(parent)) {
                throw ApiError.conflict("the parent path is an existing file: " + to);
            }
            Files.createDirectories(parent);
            Files.move(source, target);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot move: " + e.getMessage());
        }
        hotReload(owner);
        events.broadcast("file:changed",
                Jsons.stringify(new FileChanged(relativePath(target), "web")));
    }

    @Override
    public void makeDirectory(String path) {
        Path target = resolveSandbox(path);
        rejectWhitespace(path);
        ownedEntry(target);
        if (Files.exists(target)) {
            throw ApiError.conflict("already exists: " + path);
        }
        try {
            Path parent = target.getParent();
            if (Files.isRegularFile(parent)) {
                throw ApiError.conflict("the parent path is an existing file: " + path);
            }
            // mkdir -p: the target and every missing parent in one call.
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot create the directory: " + e.getMessage());
        }
    }

    @Override
    public void reveal(String path) {
        // The 422 shapes come before the sandbox's 403 gates: the panel
        // surfaces "illegal path" distinctly from "outside the macros root".
        // The -1 limit keeps trailing empties: "dir/" carries an empty
        // segment and must not silently normalize to "dir".
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || segment.indexOf('\\') >= 0) {
                throw ApiError.unprocessable("malformed reveal path: " + path);
            }
        }
        rejectWhitespace(path);
        Path target = resolveSandbox(path);
        if (!Files.exists(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        openInFileManager(target);
    }

    /**
     * Opens the path in the platform file manager. Arguments go to the
     * builder in list form — there is no shell anywhere in the chain — and
     * the commands are fixed binaries, so the only variable is a path that
     * already passed the sandbox. On Windows {@code /select,} and the path
     * go out as two arguments: as one argument, a path containing a space
     * gets quoted whole and Explorer no longer recognizes the flag, falling
     * back to opening the Documents folder instead.
     */
    private static void openInFileManager(Path target) {
        Path absolute = target.toAbsolutePath().normalize();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> command;
        if (os.contains("win")) {
            command = Files.isRegularFile(target)
                    ? List.of("explorer.exe", "/select,", absolute.toString())
                    : List.of("explorer.exe", absolute.toString());
        } else if (os.contains("mac") || os.contains("darwin")) {
            command = List.of("open", "-R", absolute.toString());
        } else {
            Path focus = Files.isRegularFile(target) ? absolute.getParent() : absolute;
            command = List.of("xdg-open", focus.toString());
        }
        try {
            new ProcessBuilder(command).start();
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot open the file manager: " + e.getMessage());
        }
    }

    /** The macro folder owning the target; the tree API never leaves one. */
    private ScriptEntry ownedEntry(Path target) {
        return ownerOf(target).orElseThrow(() -> ApiError.forbidden(
                "refusing to operate outside a macro folder"));
    }

    /**
     * Rejects the package manifest as a delete or move source/target. The
     * pre-0.9 manifest is protected as well — but only while it is the only
     * one: removing it first would leave a package without a manifest, which
     * becomes an error entry the file API cannot write into. Once a current
     * {@code neomacro.json} sits beside it, it may go (the migration does
     * that itself).
     */
    private void rejectManifestPath(Path target, Path folder, String action) {
        if (target.equals(folder.resolve(MANIFEST_FILE))) {
            throw ApiError.forbidden("the macro manifest is protected (cannot " + action + ")");
        }
        if (target.equals(folder.resolve(LEGACY_MANIFEST_FILE)) && !hasCurrentManifest(folder)) {
            throw ApiError.forbidden("the old manifest is protected while it is the only one"
                    + " (cannot " + action + "); migrate the package, or write a "
                    + MANIFEST_FILE + " first");
        }
    }

    /** Whether the folder holds a current {@code neomacro.json} (strict, no old behavior fields). */
    private static boolean hasCurrentManifest(Path folder) {
        Path json = folder.resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(json)) {
            return false;
        }
        try {
            String text = Files.readString(json, StandardCharsets.UTF_8);
            return !LegacyManifestParser.hasLegacyFields(
                    ManifestParser.readDocument(text, MANIFEST_FILE));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Created names must stay whitespace-free (NM1 signs the raw path). */
    private static void rejectWhitespace(String path) {
        for (int i = 0; i < path.length(); i++) {
            if (Character.isWhitespace(path.charAt(i))) {
                throw ApiError.unprocessable("path must not contain whitespace: " + path);
            }
        }
    }

    /**
     * Reloads the owner after a disk mutation: one watch scan reloads and
     * refreshes the fingerprint atomically while the disk echo is
     * suppressed (the caller announces by=web instead).
     */
    private LocatedError hotReload(ScriptEntry owner) {
        LocatedError error = runScanSuppressing(owner.folder(), () -> {
            LocatedError current = lastErrors.get(owner.id());
            broadcastState(owner);
            return current;
        });
        reloadDependentsOf(owner.folder());
        return error;
    }

    /**
     * Runs one watch scan with the disk echo of the given folders
     * suppressed (panel-caused mutations announce themselves instead); a
     * reload that fails still clears the suppression.
     */
    private <T> T runScanSuppressing(Path folder, Supplier<T> action) {
        suppressDiskEvents.add(folder);
        try {
            modules.checkForChanges();
            return action.get();
        } finally {
            suppressDiskEvents.remove(folder);
        }
    }

    @Override
    public FileWriteResult writeFile(String path, byte[] content, String ifMatch) {
        Path target = resolveSandbox(path);
        if (!WRITE_EXTENSIONS.contains(extensionOf(target.getFileName().toString()))) {
            throw ApiError.unprocessable(
                    "the file extension must be one of " + WRITE_EXTENSIONS);
        }
        byte[] current = null;
        if (Files.isRegularFile(target)) {
            try {
                current = Files.readAllBytes(target);
            } catch (IOException e) {
                throw new ApiError(500, ApiError.INTERNAL,
                        "cannot read the current file: " + e.getMessage());
            }
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            String currentHash = Nm1Verifier.bodyHash(current == null ? new byte[0] : current);
            if (!normalizeEtag(ifMatch).equals(currentHash)) {
                return FileWriteResult.conflict(current == null ? ""
                        : new String(current, StandardCharsets.UTF_8), currentHash);
            }
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot write the file: " + e.getMessage());
        }
        LocatedError error = null;
        Optional<ScriptEntry> owner = ownerOf(target);
        if (owner.isPresent()) {
            // The suppressed folder change becomes the by=web announcement
            // below instead of a by=disk echo.
            error = hotReload(owner.get());
        }
        events.broadcast("file:changed", Jsons.stringify(
                new FileChanged(relativePath(target), "web")));
        return FileWriteResult.saved(error);
    }

    @Override
    public MacroView createMacro(String author, String name, String description, String lifecycle) {
        ScriptMeta.Lifecycle timing = parseLifecycle(lifecycle);
        if (author == null || !NAME_PATTERN.matcher(author).matches()) {
            throw ApiError.unprocessable(
                    "the macro author must be 1-64 characters of [a-z0-9_]");
        }
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw ApiError.unprocessable(
                    "the macro name must be 1-64 characters of [a-z0-9_]");
        }
        String packageId = MacroManifest.expectedPackageId(author, name);
        // The package id is the only uniqueness key: another author may
        // already ship a package with the same bare name.
        boolean duplicate = modules.discover().stream()
                .anyMatch(entry -> entry.packageId().equals(packageId));
        Path folder = macrosDir.toAbsolutePath().normalize()
                .resolve(packageId).normalize();
        if (duplicate || Files.exists(folder)) {
            throw ApiError.conflict("a package '" + packageId + "' already exists");
        }
        String cleanDescription = description == null ? "" : oneLine(description);
        MacroManifest manifest = new MacroManifest(packageId, name, "0.0.1", author,
                cleanDescription, "", "", "", "", Map.of(), timing, Map.of(), Map.of(),
                MacroManifest.Engines.EMPTY, List.of(), List.of());
        try {
            Files.createDirectories(folder);
            Files.writeString(folder.resolve(MANIFEST_FILE), manifest.toJson(), StandardCharsets.UTF_8);
            Files.writeString(folder.resolve("index.js"), String.join("\n",
                    "// " + name + ": a NeoMacros package.",
                    "//",
                    "// The top level runs once when the package loads. It is the",
                    "// place for imports and definitions, and for anything that is",
                    "// safe to run when another package imports this one.",
                    "// Activation - key bindings, event subscriptions, background",
                    "// tasks, initial state - belongs in onLoad: the host calls it",
                    "// after every load and does not wait for it.",
                    "",
                    "/** Called after the package loaded, on every load; not awaited. */",
                    "export function onLoad() {",
                    "  neo.chat.log('" + name + " loaded');",
                    "}",
                    "",
                    "/** Called when the package unloads, before the host releases what it registered. */",
                    "export function onUnload() {",
                    "}",
                    ""), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot create the macro folder: " + e.getMessage());
        }
        return runScanSuppressing(folder, () -> modules.discover().stream()
                .filter(entry -> entry.packageId().equals(packageId))
                .findFirst()
                .map(this::view)
                .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                        "the scaffold was written but the macro did not parse")));
    }

    /** The requested load timing of a scaffold; {@code world} when none was asked for. */
    private static ScriptMeta.Lifecycle parseLifecycle(String lifecycle) {
        if (lifecycle == null || lifecycle.isBlank()) {
            return ScriptMeta.Lifecycle.WORLD;
        }
        try {
            return ScriptMeta.Lifecycle.valueOf(lifecycle.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("unknown lifecycle '" + lifecycle
                    + "' (always, world, manual)");
        }
    }

    @Override
    public void deleteMacro(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        String key = entry.id();
        String packageId = entry.packageId();
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        if (!folder.getParent().normalize().equals(root.normalize())) {
            throw ApiError.forbidden("refusing to delete outside the macros root");
        }
        Path realFolder = realPath(folder);
        Path realRoot = realPath(root);
        if (realRoot == null || realFolder == null || !realFolder.startsWith(realRoot)) {
            throw ApiError.forbidden("refusing to delete outside the macros root");
        }
        if (modules.loaded(key).isPresent()) {
            modules.unload(key);
        }
        deleteTree(folder);
        // Everything the host remembered about the package goes with it: the
        // activation, the pre-0.9 key override, the key bindings (so the
        // next start pre-registers none), and the recorded version (a
        // reinstall is an onInstall again).
        boolean hadOverride = options.keybinds.containsKey(packageId);
        if (hadOverride) {
            options.keybinds = without(options.keybinds, packageId);
        }
        activation.forget(packageId);
        keybindRegistry.forgetPackage(packageId);
        versions.forget(packageId);
        if (hadOverride && configManager != null) {
            configManager.save();
        }
        clearError(key);
        runScanSuppressing(folder, () -> null);
        var market = marketplaceService;
        if (market != null) {
            market.onMacroDeleted(packageId);
        }
    }

    /** The map without one key; the defaults are immutable, so the copy stays. */
    private static <V> Map<String, V> without(Map<String, V> map, String key) {
        Map<String, V> next = new LinkedHashMap<>(map);
        next.remove(key);
        return next;
    }

    /**
     * Finds the entry a request id refers to. The package id wins; the bare
     * manifest name still resolves, but only while it identifies exactly
     * one package (two authors may share a bare name).
     */
    private Optional<ScriptEntry> resolve(String id) {
        List<ScriptEntry> entries = modules.discover();
        Optional<ScriptEntry> exact = entries.stream()
                .filter(entry -> entry.id().equals(id) || entry.packageId().equals(id))
                .findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        List<ScriptEntry> bare = entries.stream()
                .filter(entry -> entry.manifest().name().equals(id))
                .toList();
        return bare.size() == 1 ? Optional.of(bare.get(0)) : Optional.empty();
    }

    /** The macro folder whose directory tree contains the target, if any. */
    private Optional<ScriptEntry> ownerOf(Path target) {
        return modules.discover().stream()
                .filter(entry -> target.normalize().startsWith(entry.folder().normalize()))
                .findFirst();
    }

    /**
     * Resolves a request path against the macros root behind three gates:
     * a conservative per-segment charset, lexical containment (normalize
     * plus prefix), and real-path containment (the symlink, junction, and
     * alternate-data-stream defense). Every rejection is 403.
     */
    private Path resolveSandbox(String path) {
        String[] segments = path.split("/");
        for (String segment : segments) {
            rejectBadSegment(segment);
        }
        Path root = macrosDir.toAbsolutePath().normalize();
        Path target;
        try {
            target = root.resolve(String.join("/", segments)).normalize();
        } catch (InvalidPathException e) {
            throw ApiError.forbidden("path rejected: " + path);
        }
        if (!target.startsWith(root)) {
            throw ApiError.forbidden("path escapes the macros root: " + path);
        }
        Path realRoot = realPath(root);
        if (realRoot != null) {
            // Climb to the nearest existing ancestor (new files have none of
            // their own) and verify that one against the real root.
            Path verified = nearestExistingReal(target);
            if (verified == null || !verified.startsWith(realRoot)) {
                throw ApiError.forbidden("path escapes the macros root: " + path);
            }
        }
        return target;
    }

    /** The real path of the nearest existing ancestor (the target included). */
    private static Path nearestExistingReal(Path target) {
        Path current = target;
        while (current != null) {
            Path real = realPath(current);
            if (real != null) {
                return real;
            }
            current = current.getParent();
        }
        return null;
    }

    /** Rejects empty, dot, and Windows-hostile segments outright. */
    private static void rejectBadSegment(String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                || segment.endsWith(".") || segment.endsWith(" ")) {
            throw ApiError.forbidden("path rejected");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 0x20 || c == 0x7F || ":*?\"<>|\\".indexOf(c) >= 0) {
                throw ApiError.forbidden("path rejected");
            }
        }
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The lower-case extension without the dot, or the empty string. */
    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Strips the weakness marker and quotes browsers may add to an ETag. */
    private static String normalizeEtag(String value) {
        String etag = value.strip();
        if (etag.startsWith("W/")) {
            etag = etag.substring(2);
        }
        return etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"")
                ? etag.substring(1, etag.length() - 1) : etag;
    }


    /** Collapses control characters so a description stays on one line of the scaffold. */
    private static String oneLine(String value) {
        return value.replaceAll("\\p{Cntrl}", " ");
    }

    /** A macros-root-relative forward-slash path. */
    private String relativePath(Path path) {
        return macrosDir.toAbsolutePath().normalize()
                .relativize(path.toAbsolutePath().normalize())
                .toString().replace('\\', '/');
    }

    /** Deletes a folder tree depth-first without following links. */
    private static void deleteTree(Path folder) {
        try (Stream<Path> walk = Files.walk(folder)) {
            walk.sorted(Comparator.reverseOrder()).forEach(file -> {
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot delete the macro folder: " + e.getMessage());
        }
    }

    private void broadcastState(ScriptEntry entry) {
        MacroView snapshot = view(entry);
        events.broadcast("macro:state", Jsons.stringify(new MacroState(
                snapshot.id(), snapshot.enabled(), snapshot.running(), snapshot.compat(),
                snapshot.error())));
    }

    /** The package as the panel sees it right now. */
    private MacroView view(ScriptEntry entry) {
        String key = entry.id();
        Optional<LoadedModule> module = modules.loaded(key);
        List<KeybindingView> bindings = keybindingsOf(key);
        MacroView.TriggerSummary triggers = new MacroView.TriggerSummary(
                bindings.stream().map(KeybindingView::name).toList(),
                module.map(loaded -> loaded.eventSubscriptions().stream()
                        .map(ink.tuanzi.neomacros.core.event.Subscription::pattern).sorted().toList())
                        .orElse(List.of()),
                module.map(loaded -> loaded.commands().stream().sorted().toList()).orElse(List.of()),
                module.map(LoadedModule::hooks).map(WebRuntime::hookNames).orElse(List.of()));
        LegacyFacts legacy = entry.legacy();
        boolean keypress = legacy != null && legacy.kind() == LegacyManifestParser.Kind.KEYPRESS;
        return new MacroView(
                entry.id(),
                entry.packageId(),
                entry.manifest().name(),
                entry.manifest().version(),
                entry.manifest().author(),
                lifecycleOf(entry.manifest().lifecycleOrDefault()),
                activation.isActive(key),
                module.isPresent(),
                wire(modules.compatOf(entry)),
                legacy == null ? null : new MacroView.LegacyView(
                        legacy.kind().token(),
                        keypress ? legacy.on() : null,
                        keypress && !legacy.key().isEmpty() ? legacy.key() : null,
                        keypress ? legacy.modifiers() : List.of(),
                        legacy.kind() == LegacyManifestParser.Kind.EVENT ? legacy.events() : List.of(),
                        legacy.kind() == LegacyManifestParser.Kind.SERVICES ? legacy.autostart() : null),
                entry.manifest().permissions(),
                entry.manifest().keywords(),
                triggers,
                lastErrors.get(key));
    }

    /** The exported hooks in lifecycle order: the gates first, as the host calls them. */
    private static List<String> hookNames(java.util.Set<LifecycleHook> hooks) {
        return hooks.stream().sorted(Comparator.comparingInt(Enum::ordinal))
                .map(LifecycleHook::export).toList();
    }

    /** Every key binding the registry remembers for one package, in first-registration order. */
    private List<KeybindingView> keybindingsOf(String packageId) {
        return runtimeRegistry.keybindings().stream()
                .filter(binding -> binding.packageId().equals(packageId))
                .map(WebRuntime::toKeybindingView)
                .toList();
    }

    private static KeybindingView toKeybindingView(RuntimeRegistry.Keybinding binding) {
        return new KeybindingView(binding.id(), binding.packageId(), binding.name(), binding.key(),
                binding.on(), binding.modifiers(), binding.label().isEmpty() ? null : binding.label(),
                binding.attached());
    }

    private static RuntimePackage toRuntimePackage(RuntimeRegistry.PackageState state) {
        return new RuntimePackage(
                state.id(), state.running(), state.hooks(),
                state.keybindings().stream().map(WebRuntime::toKeybindingView).toList(),
                state.events().stream().map(subscription -> new EventSubscriptionView(
                        subscription.pattern(), subscription.wildcard(), subscription.sync())).toList(),
                state.commands(),
                state.dependencies().stream().map(WebRuntime::toDependencyView).toList(),
                state.services().stream().map(WebRuntime::toDependencyView).toList());
    }

    private static DependencyView toDependencyView(RuntimeRegistry.Dependency dependency) {
        return new DependencyView(dependency.packageId(), dependency.range(),
                dependency.url() == null || dependency.url().isEmpty() ? null : dependency.url());
    }

    private static MacroLifecycle lifecycleOf(ScriptMeta.Lifecycle lifecycle) {
        return MacroLifecycle.valueOf(lifecycle.name().toLowerCase(Locale.ROOT));
    }

    private static MacroCompat wire(PackageCompat compat) {
        return MacroCompat.valueOf(compat.name().toLowerCase(Locale.ROOT));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T call(Supplier<T> task) {
        // Module mutations serialize on the shared module worker, so a panel
        // write never blocks the game main thread; the caller (HTTP thread)
        // still waits within the same budget.
        try {
            return (T) ink.tuanzi.neomacros.fabric.ModuleWorker.submit(task::get);
        } catch (TimeoutException e) {
            throw ApiError.gameThreadTimeout();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiError.gameThreadTimeout();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ApiError apiError) {
                throw apiError;
            }
            if (cause instanceof ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.ConflictException conflict) {
                throw conflict;
            }
            throw new ApiError(500, ApiError.INTERNAL,
                    cause == null ? "module worker task failed" : cause.toString());
        }
    }

    // ---- MarketplaceService.HostBridge --------------------------------------

    @Override
    public String modVersion() {
        return modVersion;
    }

    @Override
    public String gameVersion() {
        return gameVersion;
    }

    @Override
    public List<ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro> localMacros() {
        return modules.discover().stream().map(WebRuntime::toLocalMacro).toList();
    }

    /** The local macro with the given package id (the package id is the only identity key). */
    @Override
    public Optional<ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro> findLocalMacro(
            String packageId) {
        return modules.discover().stream()
                .filter(entry -> entry.packageId().equals(packageId))
                .findFirst()
                .map(WebRuntime::toLocalMacro);
    }

    private static ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro toLocalMacro(
            ScriptEntry entry) {
        return new ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro(
                entry.id(), entry.packageId(), entry.manifest().name(), entry.folder(),
                entry.manifest());
    }

    @Override
    public MacroView commitStagedPackage(
            Path stagingDir,
            MacroManifest manifest,
            boolean enabled,
            boolean isUpdate,
            ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro replacing,
            Path backupDir) {
        String packageId = manifest.packageId();
        Path root = macrosDir.toAbsolutePath().normalize();
        Path targetFolder = root.resolve(packageId).normalize();
        if (!targetFolder.startsWith(root)) {
            throw ApiError.forbidden("target folder escapes macros root");
        }

        if (replacing != null && modules.loaded(replacing.id()).isPresent()) {
            modules.unload(replacing.id());
        }
        if (modules.loaded(packageId).isPresent()) {
            modules.unload(packageId);
        }

        Path backupFolder = null;
        Path oldFolderToReplace = replacing != null ? replacing.folder().toAbsolutePath().normalize()
                : (Files.exists(targetFolder) ? targetFolder : null);
        try {
            Files.createDirectories(root);
            if (oldFolderToReplace != null && Files.exists(oldFolderToReplace)) {
                backupFolder = backupDir != null
                        ? backupDir.resolve(packageId)
                        : stagingDir.resolveSibling("backup-" + java.util.UUID.randomUUID());
                Files.createDirectories(backupFolder.getParent());
                Files.move(oldFolderToReplace, backupFolder);
            }
            if (Files.exists(targetFolder) && (oldFolderToReplace == null || !targetFolder.equals(oldFolderToReplace))) {
                deleteTree(targetFolder);
            }
            Files.move(stagingDir, targetFolder);
            // The single-package commit drops its temporary backup right away;
            // a transaction keeps it until every step has committed (the
            // service deletes the shared backupDir on success).
            if (backupFolder != null && backupDir == null && Files.exists(backupFolder)) {
                deleteTree(backupFolder);
            }
        } catch (IOException e) {
            if (backupFolder != null && Files.exists(backupFolder) && oldFolderToReplace != null
                    && !Files.exists(oldFolderToReplace)) {
                try {
                    Files.move(backupFolder, oldFolderToReplace);
                } catch (IOException ignored) {
                }
            }
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot commit installed script package: " + e.getMessage());
        }

        // Fresh install respects the requested enable flag; updates preserve
        // the user's persisted activation. Never touches options.trust.
        if (!isUpdate) {
            if (enabled) {
                activation.activate(packageId);
            } else {
                activation.deactivate(packageId, ActivationTable.USER);
            }
        }
        clearError(packageId);

        MacroView view = runScanSuppressing(targetFolder, () -> {
            ScriptEntry installed = modules.discover().stream()
                    .filter(entry -> entry.packageId().equals(packageId))
                    .findFirst()
                    .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                            "package was written but failed discovery"));
            // A package that predates the package model is listed as needing
            // migration (the view says so) and is never loaded.
            boolean shouldLoad = activation.isActive(packageId) && !installed.needsMigration();
            if (shouldLoad && modules.loaded(packageId).isEmpty()) {
                modules.loadById(packageId);
            }
            return view(installed);
        });
        events.broadcast("macros:changed", "{\"reason\":\"marketplace\"}");
        return view;
    }

    /** The panel view of one installed package, when present. */
    @Override
    public Optional<MacroView> viewOfPackage(String packageId) {
        return modules.discover().stream()
                .filter(entry -> entry.packageId().equals(packageId))
                .findFirst()
                .map(this::view);
    }

    /**
     * An aborted transaction's second half: the replaced folders move back out
     * of the shared backup and one suppressed watch scan re-discovers (and
     * re-loads, where active) the restored packages.
     */
    @Override
    public void restoreReplaced(Path backupDir, List<String> packageIds) {
        Path root = macrosDir.toAbsolutePath().normalize();
        List<Path> restored = new ArrayList<>();
        for (String packageId : packageIds) {
            Path backupFolder = backupDir.resolve(packageId);
            Path target = root.resolve(packageId).normalize();
            if (!target.startsWith(root) || !Files.exists(backupFolder) || Files.exists(target)) {
                continue;
            }
            try {
                Files.move(backupFolder, target);
                restored.add(target);
            } catch (IOException e) {
                throw new ApiError(500, ApiError.INTERNAL,
                        "cannot restore '" + packageId + "' from the install backup: " + e.getMessage());
            }
        }
        if (restored.isEmpty()) {
            return;
        }
        suppressDiskEvents.addAll(restored);
        try {
            modules.checkForChanges();
        } finally {
            suppressDiskEvents.removeAll(restored);
        }
        for (String packageId : packageIds) {
            clearError(packageId);
        }
    }

    /** One package's declared dependencies with their local status (the in-game deps command). */
    public record ScriptDependencies(String packageId,
                                     List<ink.tuanzi.neomacros.fabric.web.v1.MarketplaceDtos.MacroDependencyView> dependencies) {
    }

    /**
     * The declared dependencies (code and services) of one package — macro id
     * or package id — or of every package that declares any when
     * {@code target} is null, each with its local status. Reads discovery;
     * the caller runs it on the module worker.
     */
    public List<ScriptDependencies> dependencyStatuses(String target) {
        List<ScriptEntry> entries = modules.discover();
        Map<String, ScriptEntry> byPackage = new LinkedHashMap<>();
        for (ScriptEntry entry : entries) {
            byPackage.put(entry.packageId(), entry);
        }
        boolean all = target == null || target.isBlank();
        List<ScriptEntry> owners = all
                ? entries.stream()
                        .sorted(java.util.Comparator.comparing(ScriptEntry::packageId))
                        .toList()
                : entries.stream()
                        .filter(entry -> entry.id().equals(target) || entry.packageId().equals(target))
                        .toList();
        List<ScriptDependencies> out = new ArrayList<>();
        for (ScriptEntry owner : owners) {
            Map<String, MacroManifest.Dependency> declared = new TreeMap<>();
            declared.putAll(owner.manifest().dependencies());
            declared.putAll(owner.manifest().services());
            if (declared.isEmpty()) {
                continue;
            }
            List<ink.tuanzi.neomacros.fabric.web.v1.MarketplaceDtos.MacroDependencyView> views =
                    new ArrayList<>();
            for (Map.Entry<String, MacroManifest.Dependency> entry : declared.entrySet()) {
                ScriptEntry found = byPackage.get(entry.getKey());
                views.add(ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.dependencyStatus(
                        entry.getKey(), entry.getValue().range(),
                        found == null ? null : found.manifest().version()));
            }
            out.add(new ScriptDependencies(owner.packageId(), List.copyOf(views)));
        }
        return out;
    }

    // ---- migration ----------------------------------------------------------

    @Override
    public MigrationPlan migrationPlan(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        PackageCompat compat = modules.compatOf(entry);
        if (compat == PackageCompat.OK) {
            throw new ApiError(409, "migration_not_needed",
                    "'" + entry.id() + "' already follows the package model");
        }
        return toMigrationPlan(plan(entry, compat), compat);
    }

    @Override
    public MigrationResult applyMigration(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        PackageCompat compat = modules.compatOf(entry);
        if (compat == PackageCompat.OK) {
            throw new ApiError(409, "migration_not_needed",
                    "'" + entry.id() + "' already follows the package model");
        }
        LegacyMigrator.Plan plan = plan(entry, compat);
        String key = entry.id();
        String packageId = entry.packageId();
        if (!plan.applicable()) {
            throw new ApiError(409, "migration_not_applicable",
                    "'" + key + "' cannot be migrated automatically (" + plan.reason()
                            + "); migrate it by hand — see the migration guide");
        }
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        if (!folder.getParent().normalize().equals(root.normalize())) {
            throw ApiError.forbidden("refusing to rewrite outside the macros root");
        }
        Path entryFile = folder.resolve(plan.entryFile()).normalize();
        if (!entryFile.startsWith(folder)) {
            throw ApiError.forbidden("the entry file escapes the package folder");
        }
        Path oldManifest = folder.resolve(plan.manifestFileName()).normalize();
        Path newManifest = folder.resolve(MANIFEST_FILE).normalize();

        // The originals go outside the macros root first: the editor's
        // sandbox cannot reach them, so a bad migration can be undone by hand.
        Path backupDir = migrationBackupRoot.toAbsolutePath().normalize()
                .resolve(packageId).resolve(LocalDateTime.now().format(BACKUP_STAMP));
        try {
            Files.createDirectories(backupDir);
            backup(backupDir, plan.manifestFileName(), oldManifest);
            backup(backupDir, plan.entryFile(), entryFile);
            if (!oldManifest.equals(newManifest) && Files.isRegularFile(newManifest)) {
                // Both manifests were there (the old one won); it is overwritten too.
                backup(backupDir, MANIFEST_FILE, newManifest);
            }
            if (modules.loaded(key).isPresent()) {
                modules.unload(key);
            }
            // A switched-off package (autostart: false) stays off: the old
            // flag is not part of the new manifest.
            if (plan.deactivateAfter()) {
                activation.deactivate(packageId, ActivationTable.USER);
            }
            // The recorded version makes the next load an ordinary one, not
            // an onInstall: the package already ran on this machine.
            versions.record(packageId, plan.version());
            Files.writeString(entryFile, plan.entryAfter(), StandardCharsets.UTF_8);
            if (compat == PackageCompat.LEGACY_MANIFEST) {
                Files.writeString(newManifest, plan.manifestAfter(), StandardCharsets.UTF_8);
                if (!oldManifest.equals(newManifest)) {
                    Files.deleteIfExists(oldManifest);
                }
            }
            // The package left the old model: its pre-0.9 key override has
            // nothing left to override.
            if (options.keybinds.containsKey(packageId)) {
                options.keybinds = without(options.keybinds, packageId);
                if (configManager != null) {
                    configManager.save();
                }
            }
            clearError(key);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot migrate '" + key + "': " + e.getMessage()
                            + " (the originals are in " + backupDir + ")");
        }

        // One watch scan reloads the package and refreshes its fingerprint
        // atomically; the panel hears the changes through the announcements
        // below instead of the disk echo.
        MigrationResult result = runScanSuppressing(folder, () -> {
            ScriptEntry migrated = modules.discover().stream()
                    .filter(fresh -> fresh.packageId().equals(packageId))
                    .findFirst()
                    .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                            "'" + key + "' was rewritten but did not parse as a package"
                                    + " (the originals are in " + backupDir + ")"));
            broadcastState(migrated);
            return new MigrationResult(view(migrated), backupDir.toString(), plan.notes());
        });
        events.broadcast("file:changed",
                Jsons.stringify(new FileChanged(relativePath(entryFile), "web")));
        if (compat == PackageCompat.LEGACY_MANIFEST) {
            events.broadcast("file:changed",
                    Jsons.stringify(new FileChanged(relativePath(newManifest), "web")));
            if (!oldManifest.equals(newManifest)) {
                events.broadcast("file:changed",
                        Jsons.stringify(new FileChanged(relativePath(oldManifest), "web")));
            }
        }
        events.broadcast("macros:changed", "{\"reason\":\"migration\"}");
        return result;
    }

    /**
     * Computes the migration plan of one package that is not current: an old
     * manifest, or a current one whose entry still exports the pre-0.9 hooks
     * (then only the code changes — under the old model the host called
     * {@code startup} after load, which is the services shape).
     */
    private LegacyMigrator.Plan plan(ScriptEntry entry, PackageCompat compat) {
        LegacyPackage legacy;
        try {
            if (compat == PackageCompat.LEGACY_MANIFEST) {
                legacy = LegacyManifestParser.read(entry.folder());
            } else {
                Path file = entry.folder().resolve(MANIFEST_FILE);
                legacy = new LegacyPackage(file, Files.readString(file, StandardCharsets.UTF_8),
                        entry.manifest(), new LegacyFacts(LegacyManifestParser.Kind.SERVICES,
                        "keypress", "", List.of(), List.of(), null,
                        entry.manifest().lifecycleOrDefault()));
            }
            return LegacyMigrator.plan(legacy, relativeName(entry.folder(), entry.entryFile()),
                    Files.readString(entry.entryFile(), StandardCharsets.UTF_8), vanillaKey,
                    options.keybinds);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot read '" + entry.id() + "' for migration: " + e.getMessage());
        } catch (ink.tuanzi.neomacros.core.module.manifest.ManifestParseException e) {
            throw new ApiError(409, "migration_not_applicable",
                    "the manifest of '" + entry.id() + "' cannot be read: " + e.getMessage());
        }
    }

    /** The entry path relative to the package folder, with forward slashes. */
    private static String relativeName(Path folder, Path file) {
        return folder.relativize(file).toString().replace('\\', '/');
    }

    /** Copies one original into the backup folder, keeping its relative path. */
    private static void backup(Path backupDir, String relative, Path source) throws IOException {
        if (!Files.isRegularFile(source)) {
            return;
        }
        Path target = backupDir.resolve(relative).normalize();
        if (!target.startsWith(backupDir)) {
            throw new IOException("backup path escapes the backup folder: " + relative);
        }
        Files.createDirectories(target.getParent());
        Files.copy(source, target);
    }

    private static MigrationPlan toMigrationPlan(LegacyMigrator.Plan plan, PackageCompat compat) {
        boolean manifestChanges = compat == PackageCompat.LEGACY_MANIFEST;
        return new MigrationPlan(
                plan.packageId(),
                plan.applicable(),
                plan.reason(),
                manifestChanges ? plan.manifestFileName() : null,
                manifestChanges ? plan.manifestBefore() : null,
                manifestChanges && plan.applicable() ? plan.manifestAfter() : null,
                plan.entryFile(),
                plan.entryBefore(),
                plan.applicable() ? plan.entryAfter() : null,
                lifecycleOf(plan.lifecycle()),
                plan.deactivateAfter(),
                plan.version(),
                plan.notes());
    }

    @Override
    public void announceMarketplaceChanged() {
        events.broadcast("marketplace:changed", "{\"reason\":\"marketplace\"}");
    }

    /** The macro:state SSE payload (the package id, its activation, run state, compat, error). */
    public record MacroState(String id, boolean enabled, boolean running, MacroCompat compat,
                             LocatedError error) {
    }

    /** The file:changed SSE payload. */
    public record FileChanged(String path, String by) {
    }
}
