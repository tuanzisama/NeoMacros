package ink.tuanzi.neomacros.adapter;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

/**
 * Input sources backed by vanilla KeyMapping (tick-polled press edges) and a
 * wheel sink fed from the scroll mixin. Keybinds register into the vanilla
 * options so they surface in the controls menu. Script-registered keybinds use
 * generated handle ids; manifest-driven script bindings use the package id
 * as their id and rebind in place ({@link KeyMapping#setKey}) because fabric
 * api offers no keymapping removal.
 */
public final class FabricInputPort implements ink.tuanzi.neomacros.port.InputPort {

    private record Keybind(KeyMapping mapping, CopyOnWriteArrayList<Consumer<Integer>> sinks) {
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

    private final Map<String, Keybind> keybinds = new java.util.LinkedHashMap<>();
    private final List<DoubleConsumer> scrollSinks = new CopyOnWriteArrayList<>();
    private volatile java.util.function.Function<ink.tuanzi.neomacros.port.model.KeyPressEdge, Boolean> keyPressSink;
    private final AtomicLong handleSequence = new AtomicLong();

    /** Creates the port and starts the tick poll for press edges. */
    public FabricInputPort() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            for (Keybind keybind : keybinds.values()) {
                while (keybind.mapping().consumeClick()) {
                    for (Consumer<Integer> sink : keybind.sinks()) {
                        sink.accept(1);
                    }
                }
            }
        });
    }

    @Override
    public Object registerKeybind(String keyName, Consumer<Integer> sink) {
        String handle = "keybind-" + handleSequence.incrementAndGet();
        register(handle, "neomacros.keybind." + keyName, keyName, sink);
        return handle;
    }

    @Override
    public void registerKeyPress(String keyName, Runnable sink) {
        registerKeybind(keyName, count -> sink.run());
    }

    /**
     * Registers one manifest-driven script binding keyed by the script's
     * package id (the vanilla mapping name is {@code
     * neomacros.script.<package_id>}); rebinding the same package keeps its
     * KeyMapping and switches the bound key in place. Empty key names are
     * rejected (an unbind is represented by not registering).
     */
    @Override
    public void registerScriptBinding(String packageId, String keyName, Consumer<Integer> sink) {
        if (keyName.isEmpty()) {
            return;
        }
        String id = "script:" + packageId;
        Keybind existing = keybinds.get(id);
        if (existing != null) {
            existing.sinks().clear();
            existing.sinks().add(sink);
            existing.mapping().setKey(InputConstants.getKey(keyName));
            return;
        }
        register(id, "neomacros.script." + packageId, keyName, sink);
    }

    /**
     * Removes one script's manifest-driven binding, if present. The mapping
     * stays listed (unbound) in the controls menu since fabric api offers no
     * removal; its sinks detach so nothing fires.
     */
    @Override
    public void unregisterScriptBinding(String packageId) {
        detach("script:" + packageId);
    }

    /** Registers one keybind under a stable id. */
    private void register(String id, String translationKey, String keyName, Consumer<Integer> sink) {
        var key = InputConstants.getKey(keyName);
        //? if <1.21.11 {
        /*
        var mapping = new KeyMapping(translationKey,
                InputConstants.Type.KEYBOARD, key.getValue(), "neomacros");
        */
        //?}
        //? if >=1.21.11 {
        var mapping = newMapping(translationKey, key.getValue(), sharedCategory());
        //?}
        if (net.minecraft.client.Minecraft.getInstance().options == null) {
            // Init time: fabric api accepts registrations and keeps ordering.
            net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.registerKeyMapping(mapping);
        } else {
            // Runtime: fabric api refuses late registrations, so splice the
            // mapping into the options array directly.
            spliceKeyMapping(mapping);
        }
        keybinds.put(id, new Keybind(mapping, new CopyOnWriteArrayList<>(List.of(sink))));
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

    /** Detaches one keybind by id: sinks cleared, mapping left unbound. */
    private void detach(String id) {
        Keybind keybind = keybinds.get(id);
        if (keybind != null) {
            keybind.sinks().clear();
            keybind.mapping().setKey(InputConstants.UNKNOWN);
        }
    }

    //? if >=1.21.11 {
    /** Builds one key mapping; the input type constant renames in 26.3. */
    private static KeyMapping newMapping(String name, int key,
            net.minecraft.client.KeyMapping.Category category) {
        return new KeyMapping(name, InputConstants.Type.KEYBOARD, key, category);
    }
    //?}

    @Override
    public void unregister(Object handle) {
        if (handle instanceof String id) {
            detach(id);
        }
    }

    @Override
    public void onScroll(Consumer<Double> sink) {
        scrollSinks.add(sink::accept);
    }

    @Override
    public void onKeyPress(java.util.function.Function<ink.tuanzi.neomacros.port.model.KeyPressEdge, Boolean> sink) {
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
        var options = net.minecraft.client.Minecraft.getInstance().options;
        var accessor = (ink.tuanzi.neomacros.adapter.mixin.OptionsKeyMappingsAccessor) (Object) options;
        for (KeyMapping mapping : accessor.neomacros$keyMappings()) {
            if (mapping.getName().equals(bindName)) {
                mapping.setDown(down);
                return;
            }
        }
    }

    @Override
    public boolean bindDown(String bindName) {
        KeyMapping mapping = vanillaBind(bindName);
        return mapping != null && mapping.isDown();
    }

    @Override
    public List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds() {
        List<ink.tuanzi.neomacros.port.model.KeybindData> rows = new java.util.ArrayList<>();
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
        var key = InputConstants.getKey(keyName);
        if (key == null || key == InputConstants.UNKNOWN) {
            throw new IllegalArgumentException("invalid key: " + keyName);
        }
        mapping.setKey(key);
        KeyMapping.resetMapping();
    }

    /** Finds one vanilla keybind by name, or null. */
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
