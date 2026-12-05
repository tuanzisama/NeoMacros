package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.InputApi;
import ink.tuanzi.neomacros.core.api.KeybindRegistryStore;
import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import ink.tuanzi.neomacros.port.model.KeyPress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code neo.input.bindKey} and the keybind registry (§4.3): the mapping is
 * registered once and remembered, the player's own key always wins, a
 * changed default follows only a player who still sits on the old default,
 * and unload detaches the handler while the mapping and the entry stay.
 *
 * <p>The test lives in this package because {@code bindKey} must be called
 * by a loading package, and the module type stands in for one.</p>
 */
class InputApiBindKeyTest {

    private static final String TOGGLE = "neomacros.key.tuanzi.demo.toggle";

    /** Bridge with the vanilla mapping table and the attached handlers. */
    static final class KeybindBridge implements InputApi.InputBridge {
        final List<String> calls = new ArrayList<>();
        /** The mappings vanilla knows: translation key to the key it is bound to. */
        final Map<String, String> mappings = new LinkedHashMap<>();
        /** The attached handlers, with the edge and modifiers they were attached with. */
        final Map<String, String> attached = new LinkedHashMap<>();
        final Map<String, Consumer<KeyPress>> handlers = new LinkedHashMap<>();

        @Override
        public void ensureKeyMapping(String translationKey, String key) {
            calls.add("register:" + translationKey + "=" + key);
            mappings.put(translationKey, key);
        }

        @Override
        public String currentKey(String translationKey) {
            return mappings.get(translationKey);
        }

        @Override
        public void rebindKeyMapping(String translationKey, String key) {
            calls.add("rebind:" + translationKey + "=" + key);
            mappings.put(translationKey, key);
        }

        @Override
        public void attachKeyHandler(String translationKey, Consumer<KeyPress> handler,
                                     String on, List<String> modifiers) {
            calls.add("attach:" + translationKey + ":" + on + ":" + modifiers);
            attached.put(translationKey, on + ":" + modifiers);
            handlers.put(translationKey, handler);
        }

        @Override
        public void releaseKeyHandler(String translationKey) {
            calls.add("release:" + translationKey);
            handlers.remove(translationKey);
        }

        @Override
        public void onScroll(java.util.function.DoubleConsumer sink) {
        }

        // Injection is not this test's subject (see InputApiExpansionTest).
        @Override
        public void injectKey(String keyName, boolean down) {
        }

        @Override
        public void injectBind(String bindName, boolean down) {
        }

        @Override
        public boolean bindDown(String bindName) {
            return false;
        }

        @Override
        public java.util.List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds() {
            return List.of();
        }

        @Override
        public void setBind(String bindName, String keyName) {
        }
    }

    private final java.util.concurrent.ScheduledThreadPoolExecutor delayer =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1);
    private ScriptThreadPool pool;
    private ScriptRuntime runtime;

    @AfterEach
    void tearDown() {
        LoadTracker.end();
        delayer.shutdownNow();
        if (runtime != null) {
            runtime.close();
        }
        if (pool != null) {
            pool.close();
        }
    }

    /** A module standing in for the loading package {@code packageId}, marked as loading. */
    private static LoadedModule loading(String packageId) {
        LoadedModule module = bareModule(packageId, null);
        LoadTracker.begin(module);
        return module;
    }

    /** A module of {@code packageId} with the given context (null: no event loop). */
    private static LoadedModule bareModule(String packageId, ink.tuanzi.neomacros.core.runtime.ScriptContext context) {
        String author = packageId.substring(0, packageId.indexOf('.'));
        String name = packageId.substring(packageId.indexOf('.') + 1);
        var manifest = new ink.tuanzi.neomacros.core.module.manifest.MacroManifest(
                packageId, name, "1.0.0", author, "", "", "", "", "", Map.of(),
                ScriptMeta.Lifecycle.WORLD, Map.of(), Map.of(),
                ink.tuanzi.neomacros.core.module.manifest.MacroManifest.Engines.EMPTY, List.of(), List.of());
        ScriptEntry entry = new ScriptEntry(Path.of(packageId), manifest, null,
                Path.of(packageId, "index.js"));
        return new LoadedModule(entry, entry.entryFile(), context);
    }

    /** An engine that hosts nothing: the test only needs a context loop to unload. */
    static final class NoEngine implements ink.tuanzi.neomacros.core.runtime.ScriptEngine {
        @Override
        public EngineSession openSession(ink.tuanzi.neomacros.core.runtime.ScriptContext context, Path root) {
            return new EngineSession() {
                @Override
                public void installBindings(Map<String, Object> bindings) {
                }

                @Override
                public void importModule(String moduleName, Path sourceFile) {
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

    private InputApi api(KeybindBridge bridge, KeybindRegistryStore registry) {
        return new InputApi(bridge, delayer, registry);
    }

    @Test
    void bindKeyNeedsALoadingPackage() {
        LoadTracker.end();
        InputApi api = api(new KeybindBridge(), KeybindRegistryStore.inMemory());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> api.bindKey("toggle", "key.keyboard.j", p -> { }, null));
        assertTrue(e.getMessage().contains("must be called from a package"), e.getMessage());
    }

    @Test
    void theFirstBindRegistersTheMappingAndRemembersIt() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        loading("tuanzi.demo");
        List<Object> payloads = new ArrayList<>();

        InputApi.Subscription sub = api(bridge, registry)
                .bindKey("toggle", "key.keyboard.j", payloads::add, null);

        assertEquals(List.of("register:" + TOGGLE + "=key.keyboard.j", "attach:" + TOGGLE + ":keypress:[]"),
                bridge.calls);
        assertEquals(Optional.of(new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j",
                "keypress", List.of(), "")), registry.find("tuanzi.demo", "toggle"));
        assertEquals(TOGGLE, registry.find("tuanzi.demo", "toggle").orElseThrow().translationKey());

        // The handler receives the press in the payload shape the old manifest binding used.
        bridge.handlers.get(TOGGLE).accept(new KeyPress("keypress", "key.keyboard.j", 74, 1, List.of()));

        assertEquals(List.of(Map.of("event", "keypress", "key", "key.keyboard.j", "code", 74,
                "clicks", 1, "modifiers", List.of())), payloads);
        assertTrue(sub instanceof InputApi.Subscription);
    }

    @Test
    void thePlayersKeyWinsOverADifferentDefault() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        loading("tuanzi.demo");
        // The mapping is pre-registered and the player moved it onto K in the controls menu.
        bridge.mappings.put(TOGGLE, "key.keyboard.k");
        registry.put(new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j",
                "keypress", List.of(), ""));

        api(bridge, registry).bindKey("toggle", "key.keyboard.j", p -> { }, null);

        assertEquals(List.of("attach:" + TOGGLE + ":keypress:[]"), bridge.calls,
                "an existing mapping is neither registered nor moved");
        assertEquals("key.keyboard.k", bridge.mappings.get(TOGGLE));
    }

    @Test
    void aChangedDefaultFollowsWhileThePlayerSitsOnTheOldOne() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        loading("tuanzi.demo");
        // Pre-registered on the previous default; nobody moved it since.
        bridge.mappings.put(TOGGLE, "key.keyboard.j");
        registry.put(new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j",
                "keypress", List.of(), ""));

        api(bridge, registry).bindKey("toggle", "key.keyboard.k", p -> { }, null);

        assertEquals(List.of("rebind:" + TOGGLE + "=key.keyboard.k", "attach:" + TOGGLE + ":keypress:[]"),
                bridge.calls);
        assertEquals("key.keyboard.k", bridge.mappings.get(TOGGLE));
        assertEquals("key.keyboard.k", registry.find("tuanzi.demo", "toggle").orElseThrow().key());
    }

    @Test
    void aChangedDefaultLeavesAPlayerChosenKeyAlone() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        loading("tuanzi.demo");
        // The player chose X; the package now asks for K.
        bridge.mappings.put(TOGGLE, "key.keyboard.x");
        registry.put(new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j",
                "keypress", List.of(), ""));

        api(bridge, registry).bindKey("toggle", "key.keyboard.k", p -> { }, null);

        assertEquals(List.of("attach:" + TOGGLE + ":keypress:[]"), bridge.calls);
        assertEquals("key.keyboard.x", bridge.mappings.get(TOGGLE));
        // The new default is remembered, so the next change compares against it.
        assertEquals("key.keyboard.k", registry.find("tuanzi.demo", "toggle").orElseThrow().key());
    }

    @Test
    void optionsChooseTheEdgeAndTheModifiers() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        loading("tuanzi.demo");
        InputApi api = api(bridge, registry);

        api.bindKey("save", "key.keyboard.s", p -> { }, Map.of("on", "keydown",
                "modifiers", List.of("Shift", "alt"), "label", "Quick save"));

        String save = "neomacros.key.tuanzi.demo.save";
        assertEquals("keydown:[shift, alt]", bridge.attached.get(save));
        assertEquals(Optional.of(new KeybindRegistryStore.Entry("tuanzi.demo", "save", "key.keyboard.s",
                "keydown", List.of("shift", "alt"), "Quick save")), registry.find("tuanzi.demo", "save"));

        IllegalArgumentException edge = assertThrows(IllegalArgumentException.class,
                () -> api.bindKey("bad_edge", "key.keyboard.b", p -> { }, Map.of("on", "keyleft")));
        assertTrue(edge.getMessage().contains("options.on must be one of keypress, keydown, keyup"),
                edge.getMessage());
        IllegalArgumentException modifier = assertThrows(IllegalArgumentException.class,
                () -> api.bindKey("bad_mod", "key.keyboard.b", p -> { }, Map.of("modifiers", List.of("hyper"))));
        assertTrue(modifier.getMessage().contains("options.modifiers must be a subset of ctrl, shift, alt"),
                modifier.getMessage());
        // A rejected bind leaves nothing behind — not even the claimed name.
        api.bindKey("bad_edge", "key.keyboard.b", p -> { }, null);
        assertTrue(bridge.handlers.containsKey("neomacros.key.tuanzi.demo.bad_edge"));
    }

    @Test
    void namesFollowTheRuleAndAreUniqueInsideOnePackage() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        LoadedModule demo = loading("tuanzi.demo");
        InputApi api = api(bridge, registry);

        for (String bad : List.of("Toggle", "has-dash", "", "a".repeat(65), "with space")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> api.bindKey(bad, "key.keyboard.j", p -> { }, null), "name: '" + bad + "'");
            assertTrue(e.getMessage().contains("the binding name must be 1-64 characters"), e.getMessage());
        }
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> api.bindKey("toggle", " ", p -> { }, null));
        assertTrue(blank.getMessage().contains("keyName is required"), blank.getMessage());
        assertTrue(bridge.calls.isEmpty(), "rejected binds touch nothing: " + bridge.calls);

        InputApi.Subscription first = api.bindKey("toggle", "key.keyboard.j", p -> { }, null);
        IllegalArgumentException twice = assertThrows(IllegalArgumentException.class,
                () -> api.bindKey("toggle", "key.keyboard.k", p -> { }, null));
        assertTrue(twice.getMessage().contains("'toggle' is already bound by this package"), twice.getMessage());

        // Another package may use the same name: the mapping name carries its id.
        LoadTracker.end();
        loading("someone.else");
        api.bindKey("toggle", "key.keyboard.k", p -> { }, null);
        assertEquals(2, registry.entries().size());
        assertTrue(registry.find("someone.else", "toggle").isPresent());

        // Cancelling gives the name back.
        LoadTracker.end();
        LoadTracker.begin(demo);
        first.cancel();
        assertEquals("release:neomacros.key.tuanzi.demo.toggle", bridge.calls.get(bridge.calls.size() - 1));
        api.bindKey("toggle", "key.keyboard.k", p -> { }, null);
    }

    @Test
    void unregisterCancelsTheSubscription() {
        KeybindBridge bridge = new KeybindBridge();
        loading("tuanzi.demo");
        InputApi api = api(bridge, KeybindRegistryStore.inMemory());

        InputApi.Subscription sub = api.bindKey("toggle", "key.keyboard.j", p -> { }, null);
        api.unregister(sub);

        assertEquals("release:" + TOGGLE, bridge.calls.get(bridge.calls.size() - 1));
        assertNull(bridge.handlers.get(TOGGLE));
    }

    @Test
    void unloadDetachesTheHandlerButKeepsTheMappingAndTheEntry() {
        KeybindBridge bridge = new KeybindBridge();
        KeybindRegistryStore registry = KeybindRegistryStore.inMemory();
        pool = new ScriptThreadPool(1);
        runtime = new ScriptRuntime(new NoEngine(), null, new EventCatalog(),
                new EventBus(new EventCatalog(), Runnable::run), pool, 500);
        LoadedModule module = bareModule("tuanzi.demo", runtime.createContext("tuanzi.demo"));
        LoadTracker.begin(module);

        api(bridge, registry).bindKey("toggle", "key.keyboard.j", p -> { }, null);
        // Unloading: the release hooks run on the context loop.
        module.close();

        assertNull(bridge.handlers.get(TOGGLE), "the handler is detached");
        assertEquals("key.keyboard.j", bridge.mappings.get(TOGGLE), "the mapping stays where it is");
        assertEquals("key.keyboard.j", registry.find("tuanzi.demo", "toggle").orElseThrow().key(),
                "the registry entry stays for the next start");
        assertTrue(module.isClosed());
    }
}
