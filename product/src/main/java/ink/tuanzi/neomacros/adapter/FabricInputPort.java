package ink.tuanzi.neomacros.adapter;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;

/**
 * Input sources backed by vanilla {@link KeyMapping}: the package key
 * bindings of {@code neo.input.bindKey}, the raw key edges, and the wheel
 * sink fed from the scroll mixin.
 *
 * <p>A package key binding is one mapping with a stable name,
 * {@code neomacros.key.<package_id>.<name>}, so it survives restarts and
 * hot reloads: the host registers it during client init for every binding
 * the keybind registry remembers — before vanilla loads {@code options.txt},
 * which is what restores the player's own choice of key — and a package's
 * later {@code bindKey} call only attaches its handler. A binding first seen
 * at runtime is spliced into the live options (fabric api offers no late
 * registration). Unloading detaches the handler and nothing else; the
 * mapping stays in the controls menu on the key the player left it.</p>
 *
 * <p>Handlers run on the game main thread. {@code keypress} bindings are fed
 * by the vanilla click counter (repeats while held); {@code keydown} /
 * {@code keyup} bindings by the raw edge the keyboard mixin reports.</p>
 */
public final class FabricInputPort implements ink.tuanzi.neomacros.port.InputPort {

    /** One attached package handler: the edge it listens on, its modifiers, the callback. */
    private record Attached(String on, List<String> modifiers,
                            Consumer<ink.tuanzi.neomacros.port.model.KeyPress> handler) {
    }

    //? if >=1.21.11 {
    private static net.minecraft.client.KeyMapping.Category sharedCategory;

    /**
     * Returns the one shared mod keymapping category, registering it on
     * first use; the vanilla registry rejects duplicate identifiers, so
     * every mod keybind must reuse this instance.
     */
    static synchronized net.minecraft.client.KeyMapping.Category sharedCategory() {
        if (sharedCategory == null) {
            sharedCategory = net.minecraft.client.KeyMapping.Category.register(
                    net.minecraft.resources.Identifier.withDefaultNamespace("neomacros"));
        }
        return sharedCategory;
    }
    //?}

    /** Every package mapping this port registered, by translation key. */
    private final Map<String, KeyMapping> bindings = new ConcurrentHashMap<>();
    /** The attached handlers, by translation key. */
    private final Map<String, Attached> handlers = new ConcurrentHashMap<>();
    /** The controls-menu labels of package key bindings, by translation key (read by the language mixin). */
    private static final Map<String, String> LABELS = new ConcurrentHashMap<>();
    private final List<DoubleConsumer> scrollSinks = new CopyOnWriteArrayList<>();
    private volatile Function<ink.tuanzi.neomacros.port.model.KeyPressEdge, Boolean> keyPressSink;

    /** Creates the port and starts the tick poll for click edges. */
    public FabricInputPort() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> pollClicks());
    }

    @Override
    public void labelKeyMapping(String translationKey, String label) {
        if (label == null || label.isBlank()) {
            LABELS.remove(translationKey);
        } else {
            LABELS.put(translationKey, label);
        }
    }

    /**
     * The text the controls menu shows for a package key binding: the label
     * the package gave it, else the binding id {@code <package_id>/<name>}
     * read off the mapping name. Null for any other mapping, so vanilla
     * keeps its own translation (a pre-0.9 script binding included: it stays
     * listed under its old name until its package is migrated).
     */
    public static String displayLabel(String translationKey) {
        if (translationKey == null
                || !translationKey.startsWith(ink.tuanzi.neomacros.port.InputPort.KEY_TRANSLATION_PREFIX)) {
            return null;
        }
        String label = LABELS.get(translationKey);
        if (label != null && !label.isEmpty()) {
            return label;
        }
        // neomacros.key.<author>.<package>.<binding>: slugs carry no dots.
        String[] parts = translationKey.split("\\.");
        return parts.length == 5
                ? parts[2] + "." + parts[3] + "/" + parts[4] : null;
    }

    @Override
    public void ensureKeyMapping(String translationKey, String keyName) {
        if (bindings.containsKey(translationKey)) {
            // The mapping exists: it stays exactly where the player left it.
            return;
        }
        var key = keyOf(keyName);
        //? if <1.21.11 {
        /*
        var mapping = new KeyMapping(translationKey,
                InputConstants.Type.KEYBOARD, key.getValue(), "neomacros");
        */
        //?}
        //? if >=1.21.11 {
        var mapping = new KeyMapping(translationKey, InputConstants.Type.KEYBOARD, key.getValue(),
                sharedCategory());
        //?}
        bindings.put(translationKey, mapping);
        if (net.minecraft.client.Minecraft.getInstance().options == null) {
            // Init time, before vanilla loads options.txt: fabric api accepts
            // registrations and keeps ordering.
            net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.registerKeyMapping(mapping);
            return;
        }
        // Runtime: fabric api refuses late registrations, so splice the
        // mapping into the options array directly.
        onGameThread(() -> {
            spliceKeyMapping(mapping);
            KeyMapping.resetMapping();
        });
    }

    @Override
    public String currentKey(String translationKey) {
        KeyMapping mapping = bindings.get(translationKey);
        if (mapping != null) {
            return mapping.saveString();
        }
        // A mapping this port did not register (one the player still holds
        // from an older version): read it off the live options.
        KeyMapping live = vanillaBind(translationKey);
        return live == null ? null : live.saveString();
    }

    @Override
    public void rebindKeyMapping(String translationKey, String keyName) {
        KeyMapping mapping = bindings.get(translationKey);
        if (mapping == null) {
            return;
        }
        var key = keyOf(keyName);
        // Saved at once: a stale default left in options.txt would come back
        // on the next start and pass for the player's own choice.
        onGameThread(() -> {
            mapping.setKey(key);
            KeyMapping.resetMapping();
            var options = net.minecraft.client.Minecraft.getInstance().options;
            if (options != null) {
                options.save();
            }
        });
    }

    @Override
    public void attachKeyHandler(String translationKey,
                                 Consumer<ink.tuanzi.neomacros.port.model.KeyPress> handler,
                                 String on, List<String> modifiers) {
        handlers.put(translationKey, new Attached(on, List.copyOf(modifiers), handler));
    }

    @Override
    public void releaseKeyHandler(String translationKey) {
        handlers.remove(translationKey);
    }

    /**
     * Delivers one raw keyboard edge to the {@code keydown} / {@code keyup}
     * bindings: the edge, the bound key, and the required modifiers must all
     * match. Called by the bootstrap after the cancellable key:press verdict.
     */
    @Override
    public void fireRawKey(String keyName, int keyCode, boolean down) {
        String edge = down ? "keydown" : "keyup";
        for (Map.Entry<String, Attached> entry : handlers.entrySet()) {
            Attached attached = entry.getValue();
            KeyMapping mapping = bindings.get(entry.getKey());
            if (!attached.on().equals(edge) || mapping == null || !mapping.saveString().equals(keyName)) {
                continue;
            }
            deliver(attached, edge, keyCode, 1, mapping.saveString());
        }
    }

    /**
     * One tick: every mapping's click counter is drained whether or not a
     * handler listens (a click nobody takes must not fire later), and each
     * click reaches a {@code keypress} handler.
     */
    private void pollClicks() {
        for (Map.Entry<String, KeyMapping> binding : bindings.entrySet()) {
            while (binding.getValue().consumeClick()) {
                Attached attached = handlers.get(binding.getKey());
                if (attached != null && attached.on().equals("keypress")) {
                    String keyName = binding.getValue().saveString();
                    deliver(attached, "keypress", keyOf(keyName).getValue(), 1, keyName);
                }
            }
        }
    }

    /** Runs the handler when every one of its modifiers is held right now. */
    private void deliver(Attached attached, String event, int keyCode, int clicks, String keyName) {
        List<String> held = polledModifiers();
        for (String modifier : attached.modifiers()) {
            if (!held.contains(modifier)) {
                return;
            }
        }
        attached.handler().accept(new ink.tuanzi.neomacros.port.model.KeyPress(
                event, keyName, keyCode, clicks, held));
    }

    /**
     * Modifier names currently held, polled at dispatch time (the key-state
     * hook carries no modifier mask). The isKeyDown signature changed per
     * input back end: SDL scancode on 26.3, window+key on older nodes.
     */
    private static List<String> polledModifiers() {
        List<String> out = new ArrayList<>();
        if (keyDown("key.keyboard.left.control") || keyDown("key.keyboard.right.control")) {
            out.add("ctrl");
        }
        if (keyDown("key.keyboard.left.shift") || keyDown("key.keyboard.right.shift")) {
            out.add("shift");
        }
        if (keyDown("key.keyboard.left.alt") || keyDown("key.keyboard.right.alt")) {
            out.add("alt");
        }
        return out;
    }

    /** Whether one named key is currently held down. */
    private static boolean keyDown(String keyName) {
        int value = InputConstants.getKey(keyName).getValue();
        //? if >=26.3 {
        return InputConstants.isKeyDown(value);
        //?} elif >=26.1 {
        /*
        return InputConstants.isKeyDown(
                net.minecraft.client.Minecraft.getInstance().getWindow(), value);
        */
        //?} else {
        /*
        return InputConstants.isKeyDown(
                net.minecraft.client.Minecraft.getInstance().getWindow().getWindow(), value);
        */
        //?}
    }

    /** Resolves a vanilla key name; unknown names are a programming error. */
    private static InputConstants.Key keyOf(String keyName) {
        var key = InputConstants.getKey(keyName);
        if (key == null || key == InputConstants.UNKNOWN) {
            throw new IllegalArgumentException("unknown key: " + keyName);
        }
        return key;
    }

    /** Runs inline on the game thread, otherwise queued onto it. */
    private static void onGameThread(Runnable task) {
        var minecraft = net.minecraft.client.Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            task.run();
        } else {
            minecraft.execute(task);
        }
    }

    /** Appends one mapping to the live options keyMappings array. */
    private static void spliceKeyMapping(KeyMapping mapping) {
        var options = net.minecraft.client.Minecraft.getInstance().options;
        var accessor = (ink.tuanzi.neomacros.adapter.mixin.OptionsKeyMappingsAccessor) (Object) options;
        KeyMapping[] existing = accessor.neomacros$keyMappings();
        KeyMapping[] updated = java.util.Arrays.copyOf(existing, existing.length + 1);
        updated[existing.length] = mapping;
        accessor.neomacros$keyMappings(updated);
    }

    @Override
    public void onScroll(Consumer<Double> sink) {
        scrollSinks.add(sink::accept);
    }

    @Override
    public void onKeyPress(Function<ink.tuanzi.neomacros.port.model.KeyPressEdge, Boolean> sink) {
        keyPressSink = sink;
    }

    @Override
    public boolean fireKeyPress(ink.tuanzi.neomacros.port.model.KeyPressEdge edge) {
        return keyPressSink != null && Boolean.TRUE.equals(keyPressSink.apply(edge));
    }

    /** Injects one raw key state through the vanilla static key map. */
    @Override
    public void injectKey(String keyName, boolean down) {
        KeyMapping.set(InputConstants.getKey(keyName), down);
    }

    /** Injects one keybind state by its bind translation key. */
    @Override
    public void injectBind(String bindName, boolean down) {
        KeyMapping mapping = vanillaBind(bindName);
        if (mapping != null) {
            mapping.setDown(down);
        }
    }

    @Override
    public boolean bindDown(String bindName) {
        KeyMapping mapping = vanillaBind(bindName);
        return mapping != null && mapping.isDown();
    }

    @Override
    public List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds() {
        List<ink.tuanzi.neomacros.port.model.KeybindData> rows = new ArrayList<>();
        var options = net.minecraft.client.Minecraft.getInstance().options;
        if (options == null) {
            return rows;
        }
        for (KeyMapping mapping : options.keyMappings) {
            rows.add(new ink.tuanzi.neomacros.port.model.KeybindData(
                    mapping.getName(),
                    mapping.getTranslatedKeyMessage().getString()));
        }
        return rows;
    }

    @Override
    public void setBind(String bindName, String keyName) {
        KeyMapping mapping = vanillaBind(bindName);
        if (mapping == null) {
            throw new IllegalArgumentException("unknown keybind: " + bindName);
        }
        mapping.setKey(keyOf(keyName));
        KeyMapping.resetMapping();
    }

    /** Finds one vanilla keybind by name in the live options, or null. */
    private static KeyMapping vanillaBind(String bindName) {
        var options = net.minecraft.client.Minecraft.getInstance().options;
        if (options == null) {
            return null;
        }
        for (KeyMapping mapping : options.keyMappings) {
            if (mapping.getName().equals(bindName)) {
                return mapping;
            }
        }
        return null;
    }
}
