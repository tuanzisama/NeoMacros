package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.api.ChatApi;
import ink.tuanzi.neomacros.port.model.TextSegmentData;
import ink.tuanzi.neomacros.core.api.ThreadApi;
import ink.tuanzi.neomacros.core.api.EventsApi;
import ink.tuanzi.neomacros.core.api.ScriptApiEnvironment;
import ink.tuanzi.neomacros.core.api.StorageApi;
import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.runtime.ScriptContext;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import ink.tuanzi.neomacros.port.ChatPort;
import ink.tuanzi.neomacros.port.EntityPort;
import ink.tuanzi.neomacros.port.LifecyclePort;
import ink.tuanzi.neomacros.port.NeomacrosAdapter;
import ink.tuanzi.neomacros.port.PlayerPort;
import ink.tuanzi.neomacros.port.WorldPort;
import ink.tuanzi.neomacros.port.model.ChatComponent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full script loading chain against the real engine: annotated facades, the
 * {@code neo} global tree, event subscription, the clock primitives, and
 * the chat facade — the same path production bootstrap runs.
 */
class ScriptLoadIntegrationTest {

    @TempDir
    Path scriptsDir;

    private ScriptThreadPool pool;
    private ScriptRuntime runtime;
    private GraalJsEngine engine;
    private ScriptContext context;
    private BindingRegistry registry;
    private final List<String> chatLines = new ArrayList<>();

    /** Test adapter: chat output recorded, unimplemented ports rejected. */
    static NeomacrosAdapter adapterOf(List<String> chatLines) {
        return new NeomacrosAdapter() {
            @Override
            public LifecyclePort lifecycle() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ChatPort chat() {
                return new ChatPort() {
                    @Override
                    public void say(String message) {
                        chatLines.add("say:" + message);
                    }

                    @Override
                    public void log(String message) {
                        chatLines.add("log:" + message);
                    }

                    @Override
                    public void actionbar(String message) {
                        chatLines.add("bar:" + message);
                    }

                    @Override
                    public void renderRichText(java.util.List<TextSegmentData> segments,
                            boolean actionBar) {
                        String plain = segments.stream().map(TextSegmentData::text)
                                .collect(java.util.stream.Collectors.joining());
                        chatLines.add("rich:" + plain + ":" + actionBar + ":" + segments.size());
                    }

                    @Override
                    public void onChatReceive(java.util.function.Consumer<ChatComponent> sink) {
                    }
                };
            }

            @Override
            public WorldPort world() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.ClientPort client() {
                throw new UnsupportedOperationException();
            }

            @Override
            public EntityPort entity() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.InventoryPort inventory() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.DialogPort dialog() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.InputPort input() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.RenderPort render() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ink.tuanzi.neomacros.port.Draw3DPort draw3d() {
                throw new UnsupportedOperationException();
            }

            @Override
            public PlayerPort player() {
                throw new UnsupportedOperationException();
            }
        };
    }

    @BeforeEach
    void setUp() throws Exception {
        pool = new ScriptThreadPool(2);
        var catalog = new EventCatalog();
        catalog.scanPackage("ink.tuanzi.neomacros.core.event.def");
        var bus = new EventBus(catalog, Runnable::run);
        var adapter = adapterOf(chatLines);
        ScriptApiEnvironment.install(bus, adapter);
        registry = new BindingRegistry("26.3");
        registry.registerAll(List.of(EventsApi.class, ThreadApi.class, ChatApi.class, StorageApi.class));
        registry.promoteRootMembers("thread", List.of("sleep", "ticks", "nextTick", "runOnMain"));
        engine = new GraalJsEngine();
        runtime = new ScriptRuntime(engine, adapter, catalog, bus, pool, 500);
        context = runtime.createContext("integration");
    }

    @AfterEach
    void tearDown() {
        ScriptApiEnvironment.closeStorages();
        runtime.close();
        pool.close();
    }

    @Test
    void storagePutGetPersists(@TempDir Path storageDir) throws Exception {
        ScriptApiEnvironment.installStorage(storageDir);
        var manager = new ink.tuanzi.neomacros.core.module.ModuleManager(
                runtime, registry, PermissionView.ALLOW_ALL, scriptsDir, m -> { });
        manager.load(writeEntry(manager, "storer", String.join("\n",
                "neo.storage.put('count', { n: 7 });",
                "neo.chat.log('COUNT-' + neo.storage.get('count').n);",
                "export function startup() {}",
                "")));

        assertTrue(chatLines.contains("log:COUNT-7"), "chat lines were: " + chatLines);
        ScriptApiEnvironment.closeStorages();
        // The store is keyed by the package id, so the file follows it.
        assertTrue(Files.exists(storageDir.resolve("test.storer.json")),
                "storage file should be flushed on closeStorages");
    }

    @Test
    void loadsSmokeScriptThroughTheGlobalTree() throws Exception {
        var manager = new ink.tuanzi.neomacros.core.module.ModuleManager(
                runtime, registry, PermissionView.ALLOW_ALL, scriptsDir, m -> { });
        manager.load(writeEntry(manager, "smoke", String.join("\n",
                "let ticks = 0;",
                "neo.events.on('tick', () => {",
                "  ticks++;",
                "  if (ticks === 2) {",
                "    neo.chat.log('TICKS-OK');",
                "  }",
                "});",
                "neo.thread.sleep(10).then(() => {",
                "  neo.chat.log('SLEEP-OK');",
                "});",
                "export function startup() {}",
                "")));

        runtime.eventBus().publish("tick", 1L);
        runtime.eventBus().publish("tick", 2L);

        assertEventually(() -> chatLines.contains("log:TICKS-OK"),
                "tick handler should run; chat lines were: " + chatLines);
        assertEventually(() -> chatLines.contains("log:SLEEP-OK"),
                "sleep promise should resolve; chat lines were: " + chatLines);
    }

    @Test
    void twoAuthorsSharingABareNameLoadSideBySide(@TempDir Path storageDir) throws Exception {
        ScriptApiEnvironment.installStorage(storageDir);
        var manager = new ink.tuanzi.neomacros.core.module.ModuleManager(
                runtime, registry, PermissionView.ALLOW_ALL, scriptsDir, m -> { });
        var alice = writeEntry(manager, "alice", "shared", String.join("\n",
                "neo.storage.put('who', 'alice');",
                "neo.chat.log('FROM-' + neo.storage.get('who'));",
                "export function startup() {}",
                ""));
        var bob = writeEntry(manager, "bob", "shared", String.join("\n",
                "neo.storage.put('who', 'bob');",
                "neo.chat.log('FROM-' + neo.storage.get('who'));",
                "export function startup() {}",
                ""));

        var loadedAlice = manager.load(alice);
        var loadedBob = manager.load(bob);

        // Both stay discovered and loaded; the bare name only labels them.
        assertEquals(2, manager.entries().size());
        assertTrue(manager.loaded("alice.shared").isPresent());
        assertTrue(manager.loaded("bob.shared").isPresent());
        assertEquals("shared", loadedAlice.meta().name());
        assertEquals("shared", loadedBob.meta().name());
        // Each script reads back what it wrote: the stores are not shared by name.
        assertEventually(() -> chatLines.contains("log:FROM-alice")
                && chatLines.contains("log:FROM-bob"), "chat lines were: " + chatLines);
        ScriptApiEnvironment.closeStorages();
        assertTrue(Files.exists(storageDir.resolve("alice.shared.json")));
        assertTrue(Files.exists(storageDir.resolve("bob.shared.json")));
        assertFalse(Files.exists(storageDir.resolve("shared.json")), "no bare-name store");
    }

    /**
     * Writes one script folder (manifest + index.js) for {@code test.<name>}
     * and returns its discovery entry.
     */
    private ink.tuanzi.neomacros.core.module.ScriptEntry writeEntry(
            ink.tuanzi.neomacros.core.module.ModuleManager manager, String name, String source)
            throws Exception {
        return writeEntry(manager, "test", name, source);
    }

    /** Writes one script folder for {@code <author>.<name>} and returns its discovery entry. */
    private ink.tuanzi.neomacros.core.module.ScriptEntry writeEntry(
            ink.tuanzi.neomacros.core.module.ModuleManager manager, String author, String name,
            String source) throws Exception {
        // Identity follows the shared slug rule so the fixture is born in the
        // package_id format (no first-discovery migration involved).
        String slug = ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator.slug(name);
        String pkgId = author + "." + slug;
        Path folder = scriptsDir.resolve("event").resolve(pkgId);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.yml"),
                "package_id: " + pkgId + "\nname: " + slug + "\nversion: 1.0.0\nauthor: " + author + "\n"
                        + "config:\n  event:\n    on: [tick]\n");
        Files.writeString(folder.resolve("index.js"), source);
        return manager.discover().stream()
                .filter(e -> e.id().equals(pkgId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("entry not discovered: " + pkgId));
    }

    private static void assertEventually(java.util.function.Supplier<Boolean> condition, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return;
            }
            Thread.sleep(20);
        }
        assertEquals(true, condition.get(), message);
    }
}
