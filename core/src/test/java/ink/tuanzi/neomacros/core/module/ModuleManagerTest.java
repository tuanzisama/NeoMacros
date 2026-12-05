package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.Kind;
import ink.tuanzi.neomacros.core.runtime.ScriptContext;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.task.ScriptTask;
import ink.tuanzi.neomacros.core.task.TaskRegistry;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Module lifecycle over a stub engine: folder discovery with strict JSON
 * manifests, the needs-migration outcome, entry resolution, the load
 * protocol and its hooks, the version table, invalid-folder isolation,
 * load-phase pre-filtering, manual loads, session hooks, the activation
 * filter, watch scans, and unload teardown.
 */
class ModuleManagerTest {

    /**
     * Stub engine. It "compiles" an entry from its source text — an export
     * declared with {@code export [async] function} is a function, one
     * declared with {@code export const/let/var} is a value — and records
     * every hook call as {@code <package id>:<hook>}.
     */
    static final class StubEngine implements ScriptEngine {
        final List<String> imported = new CopyOnWriteArrayList<>();
        final List<String> trackerOwnerAtImport = new CopyOnWriteArrayList<>();
        /** Every hook call as {@code <package id>:<hook>}, in call order. */
        final List<String> hookCalls = new CopyOnWriteArrayList<>();
        /** The first argument of every hook call (null for the argument-less hooks). */
        final List<Object> hookArguments = new CopyOnWriteArrayList<>();
        /** {@code <package id>:<hook>} entries whose call rejects. */
        final Set<String> failingHooks = ConcurrentHashMap.newKeySet();
        /** {@code <package id>:<hook>} entries whose call never settles. */
        final Set<String> hangingHooks = ConcurrentHashMap.newKeySet();
        final AtomicBoolean failNext = new AtomicBoolean();
        private ScriptContext sessionContext;

        private static final Pattern FUNCTION_EXPORT =
                Pattern.compile("export\\s+(?:async\\s+)?function\\s+(\\w+)");
        private static final Pattern VALUE_EXPORT =
                Pattern.compile("export\\s+(?:const|let|var)\\s+(\\w+)");

        @Override
        public EngineSession openSession(ScriptContext context, Path moduleRoot) {
            sessionContext = context;
            return new EngineSession() {
                private String module = "?";
                private String source = "";

                @Override
                public void installBindings(java.util.Map<String, Object> bindings) {
                }

                @Override
                public void importModule(String moduleName, Path sourceFile) throws ScriptError {
                    if (failNext.getAndSet(false)) {
                        throw new ScriptError("stub failure", null, moduleName, 1, 1);
                    }
                    imported.add(moduleName);
                    module = moduleName;
                    try {
                        source = Files.readString(sourceFile);
                    } catch (IOException e) {
                        throw new ScriptError("stub cannot read the entry", e, moduleName, 1, 1);
                    }
                    // The attribution marker lives on the context loop thread.
                    var ownerKey = new CompletableFuture<String>();
                    sessionContext.loop().execute(() -> {
                        LoadedModule owner = LoadTracker.current();
                        ownerKey.complete(owner != null ? owner.id() : "(none)");
                    });
                    try {
                        trackerOwnerAtImport.add(ownerKey.get(5, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (Exception e) {
                        trackerOwnerAtImport.add("(unreadable)");
                    }
                }

                @Override
                public ExportKind exportKind(String exportName) {
                    if (declares(FUNCTION_EXPORT, exportName)) {
                        return ExportKind.FUNCTION;
                    }
                    return declares(VALUE_EXPORT, exportName) ? ExportKind.VALUE : ExportKind.MISSING;
                }

                private boolean declares(Pattern declaration, String exportName) {
                    return declaration.matcher(source).results()
                            .anyMatch(match -> match.group(1).equals(exportName));
                }

                @Override
                public CompletableFuture<Boolean> invokeExportAwait(String exportName, Object... args) {
                    if (exportKind(exportName) != ExportKind.FUNCTION) {
                        return CompletableFuture.completedFuture(false);
                    }
                    String key = module + ":" + exportName;
                    hookCalls.add(key);
                    hookArguments.add(args.length == 0 ? null : args[0]);
                    CompletableFuture<Boolean> call = new CompletableFuture<>();
                    if (failingHooks.contains(key)) {
                        call.completeExceptionally(new RuntimeException("hook boom"));
                    } else if (!hangingHooks.contains(key)) {
                        call.complete(true);
                    }
                    return call;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void clearModuleCache() {
        }

        @Override
        public void close() {
        }
    }

    /** The {@code tester.<name>} manifest in strict JSON, with optional extra field lines. */
    private static String manifest(String name, String... extraFields) {
        return "{\n"
                + "  \"package_id\": \"tester." + name + "\",\n"
                + "  \"name\": \"" + name + "\",\n"
                + "  \"version\": \"1.0.0\",\n"
                + "  \"author\": \"tester\""
                + (extraFields.length == 0 ? "" : ",\n  " + String.join(",\n  ", extraFields))
                + "\n}\n";
    }

    /** Writes one flat package folder ({@code neomacro.json} + {@code index.js}). */
    private static void writePackage(Path root, String name, String js, String... extraFields)
            throws IOException {
        writeFolder(root, "tester." + name, "neomacro.json", manifest(name, extraFields), js);
    }

    /** Writes one folder with the given manifest file name and text; a null text writes no file. */
    private static void writeFolder(Path root, String folder, String manifestName,
                                    String manifestText, String js) throws IOException {
        Path dir = root.resolve(folder);
        Files.createDirectories(dir);
        if (manifestText != null) {
            Files.writeString(dir.resolve(manifestName), manifestText);
        }
        if (js != null) {
            Files.writeString(dir.resolve("index.js"), js);
        }
    }

    private static ScriptRuntime runtime(ScriptEngine engine) {
        ScriptThreadPool pool = new ScriptThreadPool(1);
        return new ScriptRuntime(engine, null, new EventCatalog(),
                new EventBus(new EventCatalog(), Runnable::run), pool, 500);
    }

    private static ModuleManager manager(ScriptRuntime runtime, Path root,
                                         java.util.function.Consumer<String> warnings) {
        return new ModuleManager(runtime, new BindingRegistry("26.3"), PermissionView.ALLOW_ALL,
                root, warnings);
    }

    @Test
    void loadsFolderAndBuildsMetaFromManifest(@TempDir Path root) throws Exception {
        writePackage(root, "hello", "// stub", "\"permissions\": [\"fs\"]",
                "\"description\": \"does things\"");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);

            // The package id is the runtime key; the bare name only labels the module.
            assertEquals("tester.hello", module.id());
            assertEquals("tester.hello", module.meta().id());
            assertEquals("tester.hello", module.meta().packageId());
            assertEquals("hello", module.meta().name());
            assertEquals("tester.hello", module.entry().packageId());
            assertEquals("1.0.0", module.meta().version());
            assertEquals(ScriptMeta.Lifecycle.WORLD, module.meta().lifecycle());
            assertEquals(List.of("fs"), module.meta().permissions());
            assertEquals("does things", module.entry().manifest().description());
            assertTrue(manager.loaded("tester.hello").isPresent());
            assertTrue(manager.loaded("hello").isEmpty(), "the bare name is not a runtime key");
            assertEquals(PackageCompat.OK, module.entry().compat());
            assertFalse(module.context().isClosed());
            assertEquals(List.of(), engine.hookCalls, "a package without hooks is called for nothing");
        }
    }

    @Test
    void loadStoresTheResolvedPermissionViewAndHash(@TempDir Path root) throws Exception {
        writePackage(root, "gated", "// stub", "\"permissions\": [\"fs\"]");
        var engine = new StubEngine();
        var view = new PermissionView.GrantableView(java.util.Set.of());
        List<String> resolvedIds = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = new ModuleManager(rt, new BindingRegistry("26.3"),
                     (id, declared) -> {
                         resolvedIds.add(id);
                         return new PermissionViewResolver.ResolvedPermissions(view, "hash-gated");
                     },
                     root, m -> { })) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);

            // The trust gate is asked for the package id, never for the bare name.
            assertEquals(List.of("tester.gated"), resolvedIds);
            assertSame(view, module.permissionView(),
                    "the module holds the resolver's live view (runtime grants reach it)");
            assertEquals("hash-gated", module.contentHash(),
                    "the module holds the hash runtime grants key on");
            assertEquals(List.of("fs"), module.entry().manifest().permissions());
        }
    }

    @Test
    void lifecycleComesFromTheManifestAndDefaultsToWorld(@TempDir Path root) throws Exception {
        writePackage(root, "boot", "// stub", "\"lifecycle\": \"always\"");
        writePackage(root, "ondemand", "// stub", "\"lifecycle\": \"manual\"");
        writePackage(root, "session", "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.boot").isPresent());
            assertTrue(manager.loaded("tester.ondemand").isEmpty());
            assertTrue(manager.loaded("tester.session").isEmpty());

            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.session").isPresent());
            assertTrue(manager.loaded("tester.ondemand").isEmpty());
            assertEquals(ScriptMeta.Lifecycle.ALWAYS, manager.loaded("tester.boot").get().meta().lifecycle());
            assertEquals(ScriptMeta.Lifecycle.WORLD, manager.loaded("tester.session").get().meta().lifecycle());
        }
    }

    @Test
    void onePhaseLoadsInPackageIdOrder(@TempDir Path root) throws Exception {
        writePackage(root, "charlie", "// stub");
        writePackage(root, "alpha", "// stub");
        writePackage(root, "bravo", "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            assertEquals(List.of("tester.alpha", "tester.bravo", "tester.charlie"),
                    manager.loadPhase(ScriptMeta.Lifecycle.WORLD).stream().map(LoadedModule::id).toList());
        }
    }

    @Test
    void unloadRunsTheUnloadHookBeforeReleasingAndClosing(@TempDir Path root) throws Exception {
        writePackage(root, "beta", "export function onUnload() {}");
        var engine = new StubEngine();
        List<String> order = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);
            assertEquals(Set.of(LifecycleHook.ON_UNLOAD), module.hooks());
            assertTrue(module.hasHook(LifecycleHook.ON_UNLOAD));
            assertFalse(module.hasHook(LifecycleHook.ON_LOAD));
            EventBus bus = new EventBus(new EventCatalog(), Runnable::run);
            List<Object> received = new ArrayList<>();
            module.track(bus.on("tick", p -> received.add(
                    p instanceof ink.tuanzi.neomacros.core.event.EventPayloadEnvelope env ? env.payload() : p)));
            module.onRelease(() -> {
                order.add("release");
                // The package's event subscription is still live while onUnload ran.
                bus.publish("tick", 1L);
            });

            manager.unload("tester.beta");

            assertEquals(List.of("tester.beta:onUnload"), engine.hookCalls);
            assertEquals(List.of("release"), order);
            assertEquals(List.of(1L), received, "the subscription outlives onUnload");
            assertTrue(module.context().isClosed());
            assertTrue(module.isClosed());
            assertTrue(manager.loaded("tester.beta").isEmpty());
            // Unsubscribed handles no longer receive publishes.
            bus.publish("tick", 2L);
            assertEquals(List.of(1L), received);
        }
    }

    @Test
    void anOnUnloadRejectionIsReportedAndNeverBlocksTheUnload(@TempDir Path root) throws Exception {
        writePackage(root, "beta", "export function onUnload() {}");
        var engine = new StubEngine();
        engine.failingHooks.add("tester.beta:onUnload");
        List<String> warnings = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, warnings::add)) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);

            manager.unload("tester.beta");

            assertTrue(module.context().isClosed());
            assertTrue(warnings.stream().anyMatch(w -> w.contains("lifecycle hook 'onUnload' of 'tester.beta'"
                    + " failed: hook boom")), "warnings were: " + warnings);
        }
    }

    @Test
    void invalidFoldersAreCollectedWithoutBlockingOthers(@TempDir Path root) throws Exception {
        writeFolder(root, "no_manifest", "neomacro.json", null, "// stub");
        writeFolder(root, "no_author", "neomacro.json", "{\n  \"name\": \"x\"\n}\n", "// stub");
        writePackage(root, "no_entry", null);
        writePackage(root, "good", "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.good").isPresent());

            List<String> messages = manager.errors().stream().map(ScriptLoadError::message).toList();
            assertEquals(3, manager.errors().size(), "errors were: " + messages);
            assertTrue(messages.stream().anyMatch(m -> m.contains("no neomacro.json found")), messages.toString());
            assertTrue(messages.stream().anyMatch(m -> m.contains("'author'")), messages.toString());
            assertTrue(messages.stream().anyMatch(m -> m.contains("no entry file")), messages.toString());
        }
    }

    @Test
    void aBrokenManifestIsAnErrorNotAMigration(@TempDir Path root) throws Exception {
        writeFolder(root, "tester.commented", "neomacro.json",
                "{\n  // a note\n  \"package_id\": \"tester.commented\",\n  \"name\": \"commented\",\n"
                        + "  \"version\": \"1.0.0\",\n  \"author\": \"tester\"\n}\n", "// stub");
        writeFolder(root, "tester.wrong_folder", "neomacro.json", manifest("elsewhere"), "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            assertEquals(List.of(), manager.discover());
            assertEquals(2, manager.errors().size(), "errors were: " + manager.errors());
            assertTrue(manager.errors().stream().anyMatch(e -> e.message()
                    .startsWith("neomacro.json:2:3: unexpected '/' (comments are not allowed")));
            assertTrue(manager.errors().stream().anyMatch(e -> e.message().contains(
                    "folder name 'tester.wrong_folder' does not match package_id 'tester.elsewhere'")));
        }
    }

    @Test
    void legacyPackagesAreListedButNeverLoaded(@TempDir Path root) throws Exception {
        // A YAML manifest marks a legacy package whatever it holds.
        writeFolder(root, "tester.old_key", "neomacro.yml",
                "package_id: tester.old_key\nname: old_key\nversion: 1.0.0\nauthor: tester\n"
                        + "config:\n  keypress:\n    key_code: key.keyboard.j\n    on: keydown\n"
                        + "    modifiers: [alt]\n", "export function startup() {}");
        // So do the old behavior fields inside a JSON manifest.
        writeFolder(root, "tester.old_event", "neomacro.json",
                "{\n  \"package_id\": \"tester.old_event\",\n  \"name\": \"old_event\",\n"
                        + "  \"version\": \"1.0.0\",\n  \"author\": \"tester\",\n  \"category\": \"event\",\n"
                        + "  \"config\": { \"event\": { \"on\": [\"tick\"] } }\n}\n", "// stub");
        // A YAML file wins over a current-looking JSON beside it.
        writeFolder(root, "tester.both", "neomacro.json", manifest("both"), "// stub");
        writeFolder(root, "tester.both", "neomacro.yml",
                "package_id: tester.both\nname: both\nversion: 1.0.0\nauthor: tester\n", null);
        writePackage(root, "current", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            List<ScriptEntry> entries = manager.discover();
            assertEquals(4, entries.size(), "needs-migration packages are not hidden from the list");
            assertTrue(manager.errors().isEmpty(), "errors were: " + manager.errors());

            ScriptEntry key = entry(manager, "tester.old_key");
            assertTrue(key.needsMigration());
            assertEquals(PackageCompat.LEGACY_MANIFEST, key.compat());
            assertEquals(PackageCompat.LEGACY_MANIFEST, manager.compatOf(key));
            assertEquals(Kind.KEYPRESS, key.legacy().kind());
            assertEquals("key.keyboard.j", key.legacy().key());
            assertEquals("keydown", key.legacy().on());
            assertEquals(List.of("alt"), key.legacy().modifiers());
            assertEquals(ScriptMeta.Lifecycle.WORLD, key.meta().lifecycle());
            // The identity is read with the current rules.
            assertEquals("old_key", key.meta().name());
            assertEquals("1.0.0", key.meta().version());

            assertEquals(Kind.EVENT, entry(manager, "tester.old_event").legacy().kind());
            assertEquals(List.of("tick"), entry(manager, "tester.old_event").legacy().events());
            assertTrue(entry(manager, "tester.both").needsMigration());
            assertFalse(entry(manager, "tester.current").needsMigration());

            // Listed, but no load path touches them.
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.current").isPresent());
            assertEquals(1, manager.loaded().size());
            assertTrue(manager.loadById("tester.old_key").isEmpty());
            assertTrue(manager.loaded("tester.old_key").isEmpty());
            assertEquals(List.of("tester.current"), engine.imported, "a legacy entry is never imported");

            ScriptError error = assertThrows(ScriptError.class, () -> manager.load(key));
            assertEquals(ScriptError.NEEDS_MIGRATION, error.code());
            assertTrue(error.getMessage().contains("needs migration"), error.getMessage());
            // They are not errors either: the migration list owns them.
            assertTrue(manager.errors().isEmpty(), "errors were: " + manager.errors());
        }
    }

    private static ScriptEntry entry(ModuleManager manager, String id) {
        return manager.entries().stream().filter(e -> e.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void reservedExportNamesRejectTheLoad(@TempDir Path root) throws Exception {
        writePackage(root, "startup_export", "export function startup() {}");
        writePackage(root, "dispose_export", "export const dispose = () => {};");
        writePackage(root, "fine", "export function onLoad() {}\nconst disposeLater = 1;");
        var engine = new StubEngine();
        List<ScriptError> loadErrors = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.onLoadError((id, error) -> loadErrors.add(error));

            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.fine").isPresent());
            assertTrue(manager.loaded("tester.startup_export").isEmpty());
            assertTrue(manager.loaded("tester.dispose_export").isEmpty());

            assertEquals(2, loadErrors.size());
            ScriptError startup = loadErrors.stream()
                    .filter(e -> e.getMessage().contains("tester.startup_export")).findFirst().orElseThrow();
            assertEquals(ScriptError.LEGACY_STARTUP, startup.code());
            assertTrue(startup.getMessage().contains("'tester.startup_export' exports startup: packages use"
                    + " lifecycle hooks (onLoad, onUnload) since NeoMacros 0.9.0 — migrate the package"),
                    startup.getMessage());
            assertTrue(loadErrors.stream().anyMatch(e -> e.getMessage().contains("exports dispose")));
            // The rejection is remembered until the package loads, for the lists.
            assertEquals(PackageCompat.LEGACY_STARTUP, manager.compatOf(entry(manager, "tester.startup_export")));
            assertEquals(PackageCompat.OK, manager.compatOf(entry(manager, "tester.fine")));
            assertTrue(manager.errors().isEmpty(), "a reserved export is a load failure, not a discovery error");
        }
    }

    @Test
    void aHookExportedAsAValueFailsTheLoad(@TempDir Path root) throws Exception {
        writePackage(root, "bad_hook", "export const onLoad = 1;");
        var engine = new StubEngine();
        List<ScriptError> loadErrors = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.onLoadError((id, error) -> loadErrors.add(error));

            assertTrue(manager.loadPhase(ScriptMeta.Lifecycle.WORLD).isEmpty());
            assertTrue(manager.loaded("tester.bad_hook").isEmpty());

            assertEquals(1, loadErrors.size());
            assertEquals("lifecycle hook 'onLoad' of 'tester.bad_hook' must be a function",
                    loadErrors.get(0).getMessage());
            assertEquals(List.of(), engine.hookCalls);
        }
    }

    @Test
    void onLoadIsNotifiedAfterEveryLoadAndNeverWaitedFor(@TempDir Path root) throws Exception {
        writePackage(root, "notified", "export function onLoad() {}");
        var engine = new StubEngine();
        // A main loop inside onLoad is the documented use: it never settles.
        engine.hangingHooks.add("tester.notified:onLoad");

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);
            assertTrue(manager.loaded("tester.notified").isPresent(), "the load does not wait for onLoad");
            assertEquals(List.of("tester.notified:onLoad"), engine.hookCalls);
            assertEquals(List.of(), engine.hookArguments.stream().filter(java.util.Objects::nonNull).toList());
            assertEquals(Set.of(LifecycleHook.ON_LOAD), module.hooks());

            manager.reload("tester.notified");
            assertEquals(List.of("tester.notified:onLoad", "tester.notified:onLoad"), engine.hookCalls);
        }
    }

    @Test
    void anOnLoadRejectionIsARuntimeErrorAndThePackageStaysLoaded(@TempDir Path root) throws Exception {
        writePackage(root, "noisy", "export function onLoad() {}");
        var engine = new StubEngine();
        engine.failingHooks.add("tester.noisy:onLoad");
        List<Throwable> runtimeErrors = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            rt.setErrorHandler(runtimeErrors::add);

            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertTrue(manager.loaded("tester.noisy").isPresent());
            long deadline = System.currentTimeMillis() + 5000;
            while (runtimeErrors.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(1, runtimeErrors.size());
            ScriptError error = (ScriptError) runtimeErrors.get(0);
            assertEquals("lifecycle hook 'onLoad' of 'tester.noisy' failed: hook boom", error.getMessage());
            assertEquals(ScriptError.HOOK_FAILED, error.code());
        }
    }

    @Test
    void theVersionTableGatesTheFirstLoadAndEveryVersionChange(@TempDir Path root) throws Exception {
        writePackage(root, "versioned", "export function onInstall() {}\nexport function onUpdate() {}\n"
                + "export function onLoad() {}");
        var engine = new StubEngine();
        VersionTable versions = VersionTable.inMemory();
        String id = "tester.versioned";

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions);

            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertEquals(List.of(id + ":onInstall", id + ":onLoad"), engine.hookCalls);
            assertNull(engine.hookArguments.get(0), "onInstall takes no argument");
            assertEquals("1.0.0", versions.recorded(id));

            // The same version again: no gate, only the notification.
            manager.reload(id);
            assertEquals(List.of(id + ":onInstall", id + ":onLoad", id + ":onLoad"), engine.hookCalls);
            assertEquals("1.0.0", versions.recorded(id));

            // A changed version runs onUpdate with the recorded version.
            writeFolder(root, "tester.versioned", "neomacro.json",
                    manifest("versioned").replace("\"1.0.0\"", "\"1.1.0\""),
                    "export function onInstall() {}\nexport function onUpdate() {}\nexport function onLoad() {}");
            manager.reload(id);
            assertEquals(List.of(id + ":onInstall", id + ":onLoad", id + ":onLoad",
                    id + ":onUpdate", id + ":onLoad"), engine.hookCalls);
            assertEquals("1.0.0", engine.hookArguments.get(3), "onUpdate receives the previous version");
            assertEquals("1.1.0", versions.recorded(id));
        }
    }

    @Test
    void theVersionCompareIsStringEqualitySoADowngradeAlsoUpdates(@TempDir Path root) throws Exception {
        writePackage(root, "downgraded", "export function onUpdate() {}");
        VersionTable versions = VersionTable.inMemory();
        versions.record("tester.downgraded", "2.0.0");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertEquals(List.of("tester.downgraded:onUpdate"), engine.hookCalls);
            assertEquals("2.0.0", engine.hookArguments.get(0));
            assertEquals("1.0.0", versions.recorded("tester.downgraded"));
        }
    }

    @Test
    void aPackageWithoutGateHooksJustRecordsItsVersion(@TempDir Path root) throws Exception {
        writePackage(root, "plain", "export function onLoad() {}");
        VersionTable versions = VersionTable.inMemory();
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertTrue(manager.loaded("tester.plain").isPresent());
            assertEquals(List.of("tester.plain:onLoad"), engine.hookCalls);
            assertEquals("1.0.0", versions.recorded("tester.plain"));
        }
    }

    @Test
    void withoutAVersionTableNoGateRunsAndNothingIsRecorded(@TempDir Path root) throws Exception {
        writePackage(root, "ungated", "export function onInstall() {}\nexport function onLoad() {}");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertTrue(manager.loaded("tester.ungated").isPresent());
            assertEquals(List.of("tester.ungated:onLoad"), engine.hookCalls);
        }
    }

    @Test
    void aFailingGateFailsTheLoadAndRecordsNothingSoTheNextLoadRetries(@TempDir Path root) throws Exception {
        writePackage(root, "broken_install", "export function onInstall() {}\nexport function onLoad() {}"
                + "\nexport function onUnload() {}");
        var engine = new StubEngine();
        engine.failingHooks.add("tester.broken_install:onInstall");
        VersionTable versions = VersionTable.inMemory();
        List<ScriptError> loadErrors = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions);
            manager.onLoadError((id, error) -> loadErrors.add(error));

            assertTrue(manager.loadPhase(ScriptMeta.Lifecycle.WORLD).isEmpty());
            assertTrue(manager.loaded("tester.broken_install").isEmpty());
            assertNull(versions.recorded("tester.broken_install"));
            assertEquals(1, loadErrors.size());
            ScriptError error = loadErrors.get(0);
            assertEquals("lifecycle hook 'onInstall' of 'tester.broken_install' failed: hook boom;"
                    + " the package did not load and its version was not recorded", error.getMessage());
            assertEquals(ScriptError.HOOK_FAILED, error.code());
            // The package never ran: its onUnload is not called during the cleanup.
            assertEquals(List.of("tester.broken_install:onInstall"), engine.hookCalls);

            // The next load is a first install again — and may succeed.
            engine.failingHooks.clear();
            manager.reload("tester.broken_install");
            assertTrue(manager.loaded("tester.broken_install").isPresent());
            assertEquals(List.of("tester.broken_install:onInstall", "tester.broken_install:onInstall",
                    "tester.broken_install:onLoad"), engine.hookCalls);
            assertEquals("1.0.0", versions.recorded("tester.broken_install"));
        }
    }

    @Test
    void aHangingGateTimesOutAsALoadFailure(@TempDir Path root) throws Exception {
        writePackage(root, "stuck", "export function onUpdate() {}");
        VersionTable versions = VersionTable.inMemory();
        versions.record("tester.stuck", "0.9.0");
        var engine = new StubEngine();
        engine.hangingHooks.add("tester.stuck:onUpdate");
        List<ScriptError> loadErrors = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions).withGateTimeout(Duration.ofMillis(200));
            manager.onLoadError((id, error) -> loadErrors.add(error));

            assertTrue(manager.loadPhase(ScriptMeta.Lifecycle.WORLD).isEmpty());
            assertTrue(manager.loaded("tester.stuck").isEmpty());
            assertEquals("0.9.0", versions.recorded("tester.stuck"), "a failed gate leaves the record alone");
            assertEquals(1, loadErrors.size());
            assertEquals("lifecycle hook 'onUpdate' of 'tester.stuck' did not settle within 200ms"
                    + " (previous version 0.9.0); the package did not load and its version was not recorded",
                    loadErrors.get(0).getMessage());
        }
    }

    @Test
    void removingTheFolderForgetsItsRecordedVersion(@TempDir Path root) throws Exception {
        writePackage(root, "gone", "// stub");
        VersionTable versions = VersionTable.inMemory();
        versions.record("tester.gone", "1.0.0");
        versions.record("tester.stays", "1.0.0");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withVersionTable(versions);
            manager.checkForChanges();
            assertEquals("1.0.0", versions.recorded("tester.gone"));

            deleteRecursively(root.resolve("tester.gone"));
            manager.checkForChanges();

            assertNull(versions.recorded("tester.gone"));
            assertEquals("1.0.0", versions.recorded("tester.stays"), "only the removed folder is forgotten");
        }
    }

    @Test
    void sessionHooksReachOnlyThePackagesThatStayLoaded(@TempDir Path root) throws Exception {
        String hooks = "export function onWorldJoin() {}\nexport function onWorldLeave() {}"
                + "\nexport function onUnload() {}";
        writePackage(root, "resident", hooks, "\"lifecycle\": \"always\"");
        writePackage(root, "visitor", hooks);
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);

            // Entering a world: the hook fires before the world phase loads,
            // so only the package that was already loaded hears it.
            manager.fireSessionHook(LifecycleHook.ON_WORLD_JOIN);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertEquals(List.of("tester.resident:onWorldJoin"), engine.hookCalls);
            assertTrue(manager.loaded("tester.visitor").isPresent());

            // Leaving: the hook fires, then the world packages unload.
            manager.fireSessionHook(LifecycleHook.ON_WORLD_LEAVE);
            manager.unloadPhase(ScriptMeta.Lifecycle.WORLD);
            assertEquals(List.of("tester.resident:onWorldJoin", "tester.resident:onWorldLeave",
                    "tester.visitor:onUnload"), engine.hookCalls);
            assertTrue(manager.loaded("tester.visitor").isEmpty());
            assertTrue(manager.loaded("tester.resident").isPresent());
        }
    }

    @Test
    void differentAuthorsMayShareABareName(@TempDir Path root) throws Exception {
        // The package id is the only uniqueness key: both packages carry the
        // bare name "shared" and neither is rejected.
        String manifest = """
                {
                  "package_id": "%1$s.shared",
                  "name": "shared",
                  "version": "1.0.0",
                  "author": "%1$s"
                }
                """;
        writeFolder(root, "alice.shared", "neomacro.json", manifest.formatted("alice"),
                "export function onWorldJoin() {}");
        writeFolder(root, "bob.shared", "neomacro.json", manifest.formatted("bob"),
                "export function onWorldJoin() {}");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertEquals(2, manager.discover().size());
            assertTrue(manager.errors().isEmpty(), "errors were: " + manager.errors());
            LoadedModule alice = manager.loaded("alice.shared").orElseThrow();
            LoadedModule bob = manager.loaded("bob.shared").orElseThrow();
            assertEquals("shared", alice.meta().name());
            assertEquals("shared", bob.meta().name());
            assertNotSame(alice, bob);

            // Session hooks, reload, and unload address exactly one of the two.
            manager.fireSessionHook(LifecycleHook.ON_WORLD_JOIN);
            assertEquals(List.of("alice.shared:onWorldJoin", "bob.shared:onWorldJoin"), engine.hookCalls);

            manager.unload("alice.shared");
            assertTrue(manager.loaded("alice.shared").isEmpty());
            assertTrue(manager.loaded("bob.shared").isPresent());
            assertEquals("bob.shared", manager.loaded("bob.shared").get().context().name());
        }
    }

    @Test
    void entryResolutionPrefersMainOverIndex(@TempDir Path root) throws Exception {
        // B29: a declared main wins over a coexisting index.js.
        writePackage(root, "custom", "// the index that is not the entry", "\"main\": \"run/start.js\"");
        Path folder = root.resolve("tester.custom");
        Files.createDirectories(folder.resolve("run"));
        Files.writeString(folder.resolve("run").resolve("start.js"), "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.custom").isPresent());
            assertTrue(manager.loaded("tester.custom").get().source()
                    .endsWith(root.resolve("tester.custom").resolve("run").resolve("start.js")));
        }
    }

    @Test
    void aDeclaredMainMustExistEvenBesideAnIndex(@TempDir Path root) throws Exception {
        writePackage(root, "missing_main", "// stub", "\"main\": \"gone.js\"");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.missing_main").isEmpty());
            assertTrue(manager.errors().stream().anyMatch(e -> e.message().contains("no entry file")),
                    "errors were: " + manager.errors());
        }
    }

    @Test
    void entryMainCannotEscapeTheFolder(@TempDir Path root) throws Exception {
        writePackage(root, "escape", "// stub", "\"main\": \"../outside.js\"");
        Files.writeString(root.resolve("outside.js"), "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.escape").isEmpty());
            assertTrue(manager.errors().stream().anyMatch(e -> e.message()
                    .contains("manifest 'main' escapes the package folder")),
                    "errors were: " + manager.errors());
        }
    }

    @Test
    void loadPhasePrefiltersNonMatchingLifecycle(@TempDir Path root) throws Exception {
        writePackage(root, "gamma", "// stub", "\"lifecycle\": \"manual\"");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.gamma").isEmpty());
            // Pre-filtered before load: no phantom module ever instantiated.
            assertTrue(engine.imported.isEmpty());
        }
    }

    @Test
    void loadByIdStartsManualPackages(@TempDir Path root) throws Exception {
        writePackage(root, "manual", "// stub", "\"lifecycle\": \"manual\"");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.manual").isEmpty());
            assertTrue(manager.loadById("tester.manual").isPresent());
            assertTrue(manager.loaded("tester.manual").isPresent());
            assertTrue(manager.loadById("unknown").isEmpty());
        }
    }

    @Test
    void theActivationFilterSuppressesAutomaticAndManualLoads(@TempDir Path root) throws Exception {
        writePackage(root, "disabled_one", "// stub");
        writePackage(root, "enabled_one", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withAutoloadFilter(id -> id.equals("tester.enabled_one"));
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.enabled_one").isPresent());
            assertTrue(manager.loaded("tester.disabled_one").isEmpty());
            assertTrue(manager.loadById("tester.disabled_one").isEmpty());
            assertEquals(List.of("tester.enabled_one"), engine.imported);
        }
    }

    @Test
    void taskRegistryTracksActivationsAndStops(@TempDir Path root) throws Exception {
        writePackage(root, "ping", "// stub");
        writePackage(root, "boot", "// stub", "\"lifecycle\": \"always\"");
        var tasks = new TaskRegistry();
        String id = "tester.ping";

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withTaskRegistry(tasks);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);

            assertEquals(2, tasks.activeTasks().size());
            ScriptTask ping = tasks.activeTasks().stream()
                    .filter(t -> t.packageId().equals(id)).findFirst().orElseThrow();
            // Tasks carry the package id (the key panel actions unload by).
            assertEquals(id, ping.packageId());
            assertEquals("lifecycle", ping.startedBy());
            assertEquals(ScriptTask.Status.RUNNING, ping.status());

            manager.unload(id);
            assertEquals(1, tasks.activeTasks().size());
            assertEquals(1, tasks.historyTasks().size());
            assertEquals(ScriptTask.Status.STOPPED, tasks.historyTasks().get(0).status());
            assertEquals(ping.taskId(), tasks.historyTasks().get(0).taskId());
        }
    }

    @Test
    void watchScanLoadsNewReloadsChangedUnloadsDeleted(@TempDir Path root) throws Exception {
        writePackage(root, "watched", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.checkForChanges(); // first scan only registers
            assertTrue(manager.loaded("tester.watched").isEmpty());

            manager.checkForChanges(); // unchanged fingerprint, still nothing
            assertTrue(manager.loaded("tester.watched").isEmpty());

            // A new folder appears.
            writePackage(root, "fresh", "// stub");
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.fresh").isPresent());

            // A file inside the folder changes (mtime bump): a known but
            // previously unwatched-load folder loads on change.
            Path entry = root.resolve("tester.watched").resolve("index.js");
            Files.setLastModifiedTime(entry, FileTime.fromMillis(System.currentTimeMillis() + 4000));
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.watched").isPresent());
            assertEquals(1, engine.imported.stream().filter("tester.watched"::equals).count());

            // A second change reloads it.
            Files.setLastModifiedTime(entry, FileTime.fromMillis(System.currentTimeMillis() + 8000));
            manager.checkForChanges();
            assertEquals(2, engine.imported.stream().filter("tester.watched"::equals).count());

            // The folder disappears.
            deleteRecursively(root.resolve("tester.fresh"));
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.fresh").isEmpty());
        }
    }

    @Test
    void watchScanLeavesALegacyPackageAloneUntilItIsMigrated(@TempDir Path root) throws Exception {
        String legacy = "package_id: tester.moving\nname: moving\nversion: 1.0.0\nauthor: tester\n"
                + "config:\n  keypress:\n    key_code: key.keyboard.j\n";
        writeFolder(root, "tester.moving", "neomacro.yml", legacy, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.checkForChanges();
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.moving").isEmpty());
            assertTrue(manager.errors().isEmpty(), "errors were: " + manager.errors());
            // The scan never rewrites package files: the migration is the user's call.
            assertEquals(legacy, Files.readString(root.resolve("tester.moving").resolve("neomacro.yml")));

            // The migrator's writes arrive through the same watch path: the
            // package comes alive without a restart.
            writeFolder(root, "tester.moving", "neomacro.json", manifest("moving"), null);
            Files.delete(root.resolve("tester.moving").resolve("neomacro.yml"));
            manager.checkForChanges();

            assertTrue(manager.loaded("tester.moving").isPresent());
        }
    }

    @Test
    void loadAndUnloadListenersFire(@TempDir Path root) throws Exception {
        writePackage(root, "listened", "// stub");
        List<String> events = new ArrayList<>();

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.onLoad(m -> events.add("load:" + m.meta().name()));
            manager.onUnload(m -> events.add("unload:" + m.meta().name()));
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            manager.unload("tester.listened");
            assertEquals(List.of("load:listened", "unload:listened"), events);
        }
    }

    @Test
    void trackerIsAttributedDuringImport(@TempDir Path root) throws Exception {
        writePackage(root, "epsilon", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            // The marker is the loaded module, addressed by its package id.
            assertEquals(List.of("tester.epsilon"), engine.trackerOwnerAtImport);
        }
    }

    @Test
    void loadFailureIsolatesAndCleansUp(@TempDir Path root) throws Exception {
        writePackage(root, "zeta", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.discover();
            ScriptEntry entry = manager.entries().get(0);
            engine.failNext.set(true);
            assertThrows(ScriptError.class, () -> manager.load(entry));
            assertTrue(manager.loaded().isEmpty());
        }
    }

    @Test
    void legacyCategoryFoldersAreFlattenedOnDiscoveryWithoutARewrite(@TempDir Path root) throws Exception {
        String legacy = "package_id: tester.legacy\nname: legacy\nversion: 1.0.0\nauthor: tester\n"
                + "config:\n  event:\n    on: [tick]\n";
        writeFolder(root.resolve("event"), "tester.legacy", "neomacro.yml", legacy, "// stub");

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            // The folder moved to the macros root; its files are byte-for-byte what they were.
            assertFalse(Files.exists(root.resolve("event")));
            assertTrue(Files.isDirectory(root.resolve("tester.legacy")));
            assertEquals(legacy, Files.readString(root.resolve("tester.legacy").resolve("neomacro.yml")));
            // It is a legacy package now: listed, waiting for its migration.
            assertTrue(manager.loaded("tester.legacy").isEmpty());
            assertTrue(entry(manager, "tester.legacy").needsMigration());
            assertTrue(manager.errors().isEmpty(), "errors were: " + manager.errors());
        }
    }

    @Test
    void flattenSkipsConflictingRootFolders(@TempDir Path root) throws Exception {
        writePackage(root, "dup", "// stub");
        writeFolder(root.resolve("services"), "tester.dup", "neomacro.json", manifest("dup"), "// stub");
        List<String> warnings = new ArrayList<>();

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, warnings::add)) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            // The root copy loads; the legacy copy is untouched for manual resolution.
            assertTrue(manager.loaded("tester.dup").isPresent());
            assertTrue(Files.isDirectory(root.resolve("services").resolve("tester.dup")));
            assertTrue(warnings.stream().anyMatch(w -> w.contains("already exists at the macros root")),
                    "warnings were: " + warnings);
        }
    }

    @Test
    void discoveryListenersSeeTheValidEntriesOnEveryScan(@TempDir Path root) throws Exception {
        writePackage(root, "seen", "// stub");
        writeFolder(root, "tester.broken", "neomacro.json", "{", "// stub");
        List<List<String>> scans = new ArrayList<>();

        try (ScriptRuntime rt = runtime(new StubEngine());
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.onDiscovered(entries -> scans.add(entries.stream().map(ScriptEntry::id).toList()));

            assertEquals(1, manager.discover().size());
            // A second scan fires the listeners again (the host moves legacy
            // per-package state here and must also see late arrivals).
            manager.discover();
            assertEquals(List.of(List.of("tester.seen"), List.of("tester.seen")), scans,
                    "only valid entries reach the listeners, identified by package id");
            // Loading goes through discovery too, so the hook runs before any load.
            scans.clear();
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertEquals(1, scans.size());
            assertTrue(manager.loaded("tester.seen").isPresent());
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var files = Files.walk(path)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
