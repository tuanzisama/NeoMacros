package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.event.ProductionEventSet;
import ink.tuanzi.neomacros.core.module.manifest.ScriptCategory;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Module lifecycle over a stub engine: folder discovery with manifests,
 * config-block validation, entry resolution, category lifecycles, invalid-
 * folder isolation, load-phase pre-filtering, manual loads, startup dispatch,
 * manifest event auto-subscription, the autoload filter, watch scans, and
 * unload teardown.
 */
class ModuleManagerTest {

    /** Stub engine recording imports, the exports, and startup invocations. */
    static final class StubEngine implements ScriptEngine {
        final List<String> imported = new ArrayList<>();
        final List<String> trackerOwnerAtImport = new ArrayList<>();
        final List<Object> invokedPayloads = new ArrayList<>();
        final AtomicInteger disposeCalls = new AtomicInteger();
        final AtomicBoolean failNext = new AtomicBoolean();
        final AtomicBoolean exposeStartup = new AtomicBoolean();
        final AtomicBoolean hideStartup = new AtomicBoolean();
        private ink.tuanzi.neomacros.core.runtime.ScriptContext sessionContext;

        @Override
        public EngineSession openSession(ink.tuanzi.neomacros.core.runtime.ScriptContext context,
                                         java.nio.file.Path moduleRoot) {
            sessionContext = context;
            return new EngineSession() {
                @Override
                public void installBindings(Map<String, Object> bindings) {
                }

                @Override
                public void importModule(String moduleName, Path sourceFile) throws ScriptError {
                    if (failNext.getAndSet(false)) {
                        throw new ScriptError("stub failure", null, moduleName, 1, 1);
                    }
                    imported.add(moduleName);
                    // The attribution marker lives on the context loop thread.
                    var ownerKey = new java.util.concurrent.CompletableFuture<String>();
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
                public Optional<Runnable> readExportedFunction(String exportName) {
                    if (exportName.equals("dispose")) {
                        return Optional.of(disposeCalls::incrementAndGet);
                    }
                    if (exportName.equals(ModuleManager.STARTUP_EXPORT) && !hideStartup.get()) {
                        return Optional.of(() -> { });
                    }
                    return Optional.empty();
                }

                @Override
                public CompletableFuture<Boolean> invokeExport(String exportName, Object payload) {
                    if (exposeStartup.get()) {
                        invokedPayloads.add(payload instanceof ink.tuanzi.neomacros.core.event.EventPayloadEnvelope envelope ? envelope.payload() : payload);
                        return CompletableFuture.completedFuture(true);
                    }
                    return CompletableFuture.completedFuture(false);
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

    /** Writes one flat script folder with a YAML manifest and an index.js entry. */
    private static void writeScript(Path root, String folder,
                                    String manifestYaml, String js) throws IOException {
        Path dir = root.resolve(folder);
        Files.createDirectories(dir);
        if (manifestYaml != null) {
            Files.writeString(dir.resolve("neomacro.yml"), manifestYaml);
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

    private static final String MANIFEST = """
            package_id: tester.%1$s
            name: %1$s
            version: 1.0.0
            author: tester
            """;

    private static final String EVENT_CONFIG = "config:\n  event:\n    on: [tick]\n";

    private static final String KEYPRESS_CONFIG = "config:\n  keypress: {}\n";

    @Test
    void loadsFolderAndBuildsMetaFromManifest(@TempDir Path root) throws Exception {
        writeScript(root, "tester.hello",
                MANIFEST.formatted("hello") + EVENT_CONFIG + "permissions:\n  - fs\n", "// stub");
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
            assertTrue(manager.loaded("tester.hello").isPresent());
            assertTrue(manager.loaded("hello").isEmpty(), "the bare name is not a runtime key");
            assertEquals(ScriptCategory.EVENT, module.entry().category());
            assertFalse(module.context().isClosed());
        }
    }

    @Test
    void loadStoresTheResolvedPermissionViewAndHash(@TempDir Path root) throws Exception {
        writeScript(root, "tester.gated",
                MANIFEST.formatted("gated") + EVENT_CONFIG + "permissions:\n  - fs\n", "// stub");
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
    void categorySuppliesDefaultLifecycle(@TempDir Path root) throws Exception {
        writeScript(root, "tester.svc", MANIFEST.formatted("svc"), "// stub");
        writeScript(root, "tester.key", MANIFEST.formatted("key") + KEYPRESS_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.svc").isPresent());
            assertTrue(manager.loaded("tester.key").isEmpty());

            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.key").isPresent());
            assertEquals(ScriptMeta.Lifecycle.ALWAYS, manager.loaded("tester.svc").get().meta().lifecycle());
        }
    }

    @Test
    void serviceLifecycleOverridesCategoryDefault(@TempDir Path root) throws Exception {
        writeScript(root, "tester.late",
                MANIFEST.formatted("late") + "config:\n  service:\n    lifecycle: world\n", "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertTrue(manager.loaded("tester.late").isEmpty());
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.late").isPresent());
            assertEquals(ScriptMeta.Lifecycle.WORLD, manager.loaded("tester.late").get().meta().lifecycle());
        }
    }

    @Test
    void unloadRunsDisposeUnsubscribesAndCloses(@TempDir Path root) throws Exception {
        writeScript(root, "tester.beta", MANIFEST.formatted("beta") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            LoadedModule module = manager.loadPhase(ScriptMeta.Lifecycle.WORLD).get(0);
            AtomicInteger disposeCalls = engine.disposeCalls;
            EventBus bus = new EventBus(new EventCatalog(), Runnable::run);
            AtomicReference<Object> received = new AtomicReference<>();
            module.track(bus.on("tick", p -> received.set( p instanceof ink.tuanzi.neomacros.core.event.EventPayloadEnvelope env ? env.payload() : p)));

            manager.unload("tester.beta");

            assertTrue(module.context().isClosed());
            assertEquals(1, disposeCalls.get());
            assertTrue(manager.loaded("tester.beta").isEmpty());
            // Unsubscribed handles no longer receive publishes.
            bus.publish("tick", 1L);
            assertTrue(received.get() == null);
        }
    }

    @Test
    void invalidFoldersAreCollectedWithoutBlockingOthers(@TempDir Path root) throws Exception {
        writeScript(root, "no_manifest", null, "// stub");
        writeScript(root, "no_author", "name: x\nversion: 1.0.0\n", "// stub");
        writeScript(root, "tester.no_entry", MANIFEST.formatted("no_entry") + EVENT_CONFIG, null);
        writeScript(root, "tester.good", MANIFEST.formatted("good") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.good").isPresent());

            List<String> messages = manager.errors().stream().map(ScriptLoadError::message).toList();
            assertEquals(3, manager.errors().size());
            assertTrue(messages.stream().anyMatch(m -> m.contains("no neomacro")));
            assertTrue(messages.stream().anyMatch(m -> m.contains("'author'")));
            assertTrue(messages.stream().anyMatch(m -> m.contains("no entry file")));
        }
    }

    @Test
    void differentAuthorsMayShareABareName(@TempDir Path root) throws Exception {
        // The package id is the only uniqueness key: both packages carry the
        // bare name "shared" and neither is rejected.
        String manifest = """
                package_id: %1$s.shared
                name: shared
                version: 1.0.0
                author: %1$s
                """;
        writeScript(root, "alice.shared", manifest.formatted("alice")
                + "config:\n  keypress:\n    key_code: key.keyboard.j\n", "// stub");
        writeScript(root, "bob.shared", manifest.formatted("bob")
                + "config:\n  keypress:\n    key_code: key.keyboard.k\n", "// stub");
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
            assertEquals("key.keyboard.j", alice.entry().effectiveKey(Map.of()));
            assertEquals("key.keyboard.k", bob.entry().effectiveKey(Map.of()));
            // Key overrides are read by package id, so one author's rebind
            // never leaks onto the other author's same-named package.
            assertEquals("key.keyboard.z",
                    alice.entry().effectiveKey(Map.of("alice.shared", "key.keyboard.z")));
            assertEquals("key.keyboard.k",
                    bob.entry().effectiveKey(Map.of("alice.shared", "key.keyboard.z")));

            // Triggers, reload, and unload address exactly one of the two.
            engine.exposeStartup.set(true);
            assertTrue(manager.trigger("bob.shared", Map.of("who", "bob")));
            assertFalse(manager.trigger("shared", Map.of()), "the bare name is not a key");
            assertEventually(() -> engine.invokedPayloads.size() == 1,
                    "payloads were: " + engine.invokedPayloads);
            assertEquals(Map.of("who", "bob"), engine.invokedPayloads.get(0));

            manager.unload("alice.shared");
            assertTrue(manager.loaded("alice.shared").isEmpty());
            assertTrue(manager.loaded("bob.shared").isPresent());
        }
    }

    @Test
    void keypressFoldersRequireTheKeypressConfig(@TempDir Path root) throws Exception {
        writeScript(root, "tester.bare", MANIFEST.formatted("bare") + "category: keypress\n", "// stub");
        writeScript(root, "tester.fine", MANIFEST.formatted("fine") + KEYPRESS_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.bare").isEmpty());
            assertTrue(manager.loaded("tester.fine").isPresent());
            assertTrue(manager.errors().stream()
                    .anyMatch(e -> e.message().contains("config.keypress")));
        }
    }

    @Test
    void entryResolutionPrefersIndexThenMain(@TempDir Path root) throws Exception {
        Path folder = root.resolve("tester.custom");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.yml"),
                MANIFEST.formatted("custom") + EVENT_CONFIG + "main: run/start.js\n");
        Files.createDirectories(folder.resolve("run"));
        Files.writeString(folder.resolve("run").resolve("start.js"), "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.custom").isPresent());
            assertTrue(manager.loaded("tester.custom").get().source()
                    .endsWith(root.resolve("tester.custom").resolve("run").resolve("start.js")));
        }
    }

    @Test
    void entryMainCannotEscapeTheFolder(@TempDir Path root) throws Exception {
        Path folder = root.resolve("tester.escape");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.yml"),
                MANIFEST.formatted("escape") + EVENT_CONFIG + "main: ../outside.js\n");
        Files.writeString(root.resolve("outside.js"), "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.escape").isEmpty());
            assertTrue(manager.errors().stream().anyMatch(e -> e.message().contains("no entry file")));
        }
    }

    @Test
    void loadPhasePrefiltersNonMatchingLifecycle(@TempDir Path root) throws Exception {
        writeScript(root, "tester.gamma", MANIFEST.formatted("gamma") + KEYPRESS_CONFIG, "// stub");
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
    void loadByIdStartsManualScripts(@TempDir Path root) throws Exception {
        writeScript(root, "tester.manual",
                MANIFEST.formatted("manual") + "config:\n  service:\n    lifecycle: manual\n", "// stub");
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

    /** Bounded poll: waits until the condition holds (test-side async settle). */
    private static void assertEventually(java.util.function.Supplier<Boolean> condition,
                                         String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.get(), message);
    }

    @Test
    void triggerDispatchesToStartupExport(@TempDir Path root) throws Exception {
        writeScript(root, "tester.ping",
                MANIFEST.formatted("ping") + "config:\n  keypress:\n    key_code: key.keyboard.j\n",
                "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            engine.exposeStartup.set(true);

            assertTrue(manager.trigger("tester.ping", Map.of("key", "key.keyboard.j")));
            assertFalse(manager.trigger("tester.absent", Map.of()));
            // Let the queued invocation run on the context loop.
            assertEventually(() -> engine.invokedPayloads.size() == 1,
                    "payloads were: " + engine.invokedPayloads);
        }
    }

    @Test
    void eventOnAutoSubscribesStartup(@TempDir Path root) throws Exception {
        writeScript(root, "tester.sub", MANIFEST.formatted("sub") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            engine.exposeStartup.set(true);
            LoadedModule module = manager.loaded("tester.sub").get();

            rt.eventBus().publish("tick", Map.of("n", 1));

            assertEventually(() -> engine.invokedPayloads.size() == 1,
                    "payloads were: " + engine.invokedPayloads);
            assertEquals(Map.of("n", 1), engine.invokedPayloads.get(0));

            // Unload tears the auto-subscription down: no further dispatch.
            manager.unload("tester.sub");
            rt.eventBus().publish("tick", Map.of("n", 2));
            Thread.sleep(100);
            assertEquals(1, engine.invokedPayloads.size(),
                    "payloads were: " + engine.invokedPayloads);
        }
    }

    @Test
    void eventOnNamesValidateAgainstTheCatalog(@TempDir Path root) throws Exception {
        writeScript(root, "tester.bad_event",
                MANIFEST.formatted("bad_event") + "config:\n  event:\n    on: [totally:bogus]\n", "// stub");
        writeScript(root, "tester.good_event",
                MANIFEST.formatted("good_event") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();
        EventCatalog catalog = new EventCatalog();
        catalog.registerAll(ProductionEventSet.records());

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            List<String> loadErrors = new ArrayList<>();
            List<String> failedIds = new ArrayList<>();
            manager.onLoadError((id, error) -> {
                failedIds.add(id);
                loadErrors.add(error.getMessage());
            });
            manager.withEventCatalog(catalog);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.bad_event").isEmpty());
            assertTrue(manager.loaded("tester.good_event").isPresent());
            // Surfaces key their per-module error state by package id.
            assertEquals(List.of("tester.bad_event"), failedIds);
            assertEquals(1, loadErrors.size());
            assertTrue(loadErrors.get(0).contains("unknown event 'totally:bogus'"), loadErrors.get(0));
            assertTrue(loadErrors.get(0).contains("available events:"), loadErrors.get(0));
            assertTrue(loadErrors.get(0).contains("tick"), loadErrors.get(0));
        }
    }

    @Test
    void missingStartupExportIsALoadError(@TempDir Path root) throws Exception {
        writeScript(root, "tester.old_style", MANIFEST.formatted("old_style") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();
        engine.hideStartup.set(true);

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            List<String> loadErrors = new ArrayList<>();
            manager.onLoadError((id, error) -> loadErrors.add(error.getMessage()));
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.old_style").isEmpty());
            assertEquals(1, loadErrors.size());
            assertTrue(loadErrors.get(0).contains("must export"), loadErrors.get(0));
            assertTrue(loadErrors.get(0).contains("startup"), loadErrors.get(0));
        }
    }

    @Test
    void servicesGetStartupOnActivation(@TempDir Path root) throws Exception {
        writeScript(root, "tester.boot", MANIFEST.formatted("boot"), "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            engine.exposeStartup.set(true);
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            assertEventually(() -> engine.invokedPayloads.size() == 1,
                    "payloads were: " + engine.invokedPayloads);
            assertEquals(Map.of(), engine.invokedPayloads.get(0));
        }
    }

    @Test
    void autoloadFilterSuppressesAutomaticAndManualLoads(@TempDir Path root) throws Exception {
        writeScript(root, "tester.disabled_one", MANIFEST.formatted("disabled_one") + EVENT_CONFIG, "// stub");
        writeScript(root, "tester.enabled_one", MANIFEST.formatted("enabled_one") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withAutoloadFilter(id -> id.equals("tester.enabled_one"));
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.enabled_one").isPresent());
            assertTrue(manager.loaded("tester.disabled_one").isEmpty());
            assertTrue(manager.loadById("tester.disabled_one").isEmpty());
        }
    }

    @Test
    void taskRegistryTracksActivationsTriggersAndStops(@TempDir Path root) throws Exception {
        writeScript(root, "tester.ping", MANIFEST.formatted("ping") + KEYPRESS_CONFIG, "// stub");
        writeScript(root, "tester.boot", MANIFEST.formatted("boot"), "// stub");
        var engine = new StubEngine();
        var tasks = new ink.tuanzi.neomacros.core.task.TaskRegistry();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.withTaskRegistry(tasks);
            engine.exposeStartup.set(true);
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);

            assertEquals(2, tasks.activeTasks().size());
            var ping = tasks.activeTasks().stream()
                    .filter(t -> t.macro().equals("ping")).findFirst().orElseThrow();
            var boot = tasks.activeTasks().stream()
                    .filter(t -> t.macro().equals("boot")).findFirst().orElseThrow();
            // Tasks carry the package id (the key panel actions unload by)
            // next to the display name.
            assertEquals("tester.ping", ping.packageId());
            assertEquals("tester.boot", boot.packageId());

            manager.trigger("tester.ping", Map.of("key", "key.keyboard.j"));
            assertEventually(() -> ping.triggerCount() == 1, "trigger count was " + ping.triggerCount());
            // The service activation call counts as its first trigger.
            assertEventually(() -> boot.triggerCount() == 1, "service trigger count was " + boot.triggerCount());

            manager.unload("tester.ping");
            assertEquals(1, tasks.activeTasks().size());
            assertEquals(1, tasks.historyTasks().size());
            assertEquals(ink.tuanzi.neomacros.core.task.ScriptTask.Status.STOPPED,
                    tasks.historyTasks().get(0).status());
            assertEquals(ping.taskId(), tasks.historyTasks().get(0).taskId());
            assertEquals("keypress", tasks.historyTasks().get(0).category().dirName());
        }
    }

    @Test
    void watchScanLoadsNewReloadsChangedUnloadsDeleted(@TempDir Path root) throws Exception {
        writeScript(root, "tester.watched", MANIFEST.formatted("watched") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.checkForChanges(); // first scan only registers
            assertTrue(manager.loaded("tester.watched").isEmpty());

            manager.checkForChanges(); // unchanged fingerprint, still nothing
            assertTrue(manager.loaded("tester.watched").isEmpty());

            // A new folder appears.
            writeScript(root, "tester.fresh", MANIFEST.formatted("fresh") + EVENT_CONFIG, "// stub");
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.fresh").isPresent());

            // A file inside the folder changes (mtime bump): a known but
            // previously unwatched-load folder loads on change.
            Path entry = root.resolve("tester.watched").resolve("index.js");
            Files.setLastModifiedTime(entry, FileTime.fromMillis(System.currentTimeMillis() + 4000));
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.watched").isPresent());
            assertEquals(1, engine.imported.stream().filter("watched"::equals).count());

            // A second change reloads it.
            Files.setLastModifiedTime(entry, FileTime.fromMillis(System.currentTimeMillis() + 8000));
            manager.checkForChanges();
            assertEquals(2, engine.imported.stream().filter("watched"::equals).count());

            // The folder disappears.
            deleteRecursively(root.resolve("tester.fresh"));
            manager.checkForChanges();
            assertTrue(manager.loaded("tester.fresh").isEmpty());
        }
    }

    @Test
    void loadAndUnloadListenersFire(@TempDir Path root) throws Exception {
        writeScript(root, "tester.listened", MANIFEST.formatted("listened") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();
        List<String> events = new ArrayList<>();

        try (ScriptRuntime rt = runtime(engine);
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
        writeScript(root, "tester.epsilon", MANIFEST.formatted("epsilon") + EVENT_CONFIG, "// stub");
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
        writeScript(root, "tester.zeta", MANIFEST.formatted("zeta") + EVENT_CONFIG, "// stub");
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
    void categoryComesFromTheManifestDeclaration(@TempDir Path root) throws Exception {
        // Declared keypress with only an event config: validation keys on the
        // declaration, so the missing config.keypress block rejects it.
        writeScript(root, "tester.declared",
                MANIFEST.formatted("declared") + "category: keypress\n" + EVENT_CONFIG, "// stub");
        writeScript(root, "tester.matched",
                MANIFEST.formatted("matched") + "category: event\n" + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.matched").isPresent());
            assertEquals(ScriptCategory.EVENT,
                    manager.loaded("tester.matched").get().entry().category());
            assertTrue(manager.loaded("tester.declared").isEmpty());
            assertTrue(manager.errors().stream()
                    .anyMatch(e -> e.message().contains("config.keypress")));
        }
    }

    @Test
    void invalidCategoryTokenIsRejected(@TempDir Path root) throws Exception {
        writeScript(root, "tester.bogus",
                MANIFEST.formatted("bogus") + "category: bogus\n" + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);
            assertTrue(manager.loaded("tester.bogus").isEmpty());
            assertTrue(manager.errors().stream().anyMatch(e -> e.message()
                    .contains("must be one of keypress, event, services")));
        }
    }

    @Test
    void legacyCategoryFoldersAreFlattenedOnDiscovery(@TempDir Path root) throws Exception {
        writeScript(root.resolve("event"), "tester.legacy",
                MANIFEST.formatted("legacy") + EVENT_CONFIG, "// stub");
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, m -> { })) {
            manager.loadPhase(ScriptMeta.Lifecycle.WORLD);

            assertTrue(manager.loaded("tester.legacy").isPresent());
            assertEquals(ScriptCategory.EVENT,
                    manager.loaded("tester.legacy").get().entry().category());
            // The folder moved to the macros root and its manifest declares the type.
            assertFalse(Files.exists(root.resolve("event")));
            assertTrue(Files.isDirectory(root.resolve("tester.legacy")));
            String manifest = Files.readString(
                    root.resolve("tester.legacy").resolve("neomacro.yml"));
            assertTrue(manifest.contains("category: \"event\""), manifest);
            assertTrue(manager.errors().isEmpty());
        }
    }

    @Test
    void flattenSkipsConflictingRootFolders(@TempDir Path root) throws Exception {
        writeScript(root, "tester.dup", MANIFEST.formatted("dup"), "// stub");
        writeScript(root.resolve("services"), "tester.dup", MANIFEST.formatted("dup"), "// stub");
        List<String> warnings = new ArrayList<>();
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
             ModuleManager manager = manager(rt, root, warnings::add)) {
            manager.loadPhase(ScriptMeta.Lifecycle.ALWAYS);

            // The root copy loads; the legacy copy is untouched for manual resolution.
            assertTrue(manager.loaded("tester.dup").isPresent());
            assertTrue(Files.isDirectory(root.resolve("services").resolve("tester.dup")));
            assertTrue(warnings.stream().anyMatch(w -> w.contains("already exists at the macros root")),
                    "warnings were: " + warnings);
        }
    }

    @Test
    void discoveryListenersSeeTheValidEntriesOnEveryScan(@TempDir Path root) throws Exception {
        writeScript(root, "tester.seen", MANIFEST.formatted("seen") + EVENT_CONFIG, "// stub");
        writeScript(root, "tester.broken", null, "// stub");
        List<List<String>> scans = new ArrayList<>();
        var engine = new StubEngine();

        try (ScriptRuntime rt = runtime(engine);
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
