package ink.tuanzi.neomacros.port;

import ink.tuanzi.neomacros.port.model.KeyPress;
import ink.tuanzi.neomacros.port.model.KeyPressEdge;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Input sources: the package key bindings (surfaced in the vanilla controls
 * menu), raw key press/release streams, and the mouse wheel.
 *
 * <p>A key binding is a vanilla {@code KeyMapping} with a stable name,
 * {@code neomacros.key.<package_id>.<name>}. The host registers it during
 * client init for every binding the keybind registry remembers, which is
 * before vanilla loads {@code options.txt} — that is what lets the player's
 * own choice of key survive a restart. A binding registered later in the
 * session is spliced in at runtime.</p>
 *
 * <p>Sinks run on the game main thread in registration order.</p>
 */
public interface InputPort {

    /** Vanilla mapping name prefix of every package key binding. */
    String KEY_TRANSLATION_PREFIX = "neomacros.key.";

    /**
     * Ensures a key mapping named {@code translationKey} exists, bound to
     * {@code key}. A mapping that exists already is left exactly as it is
     * (in particular on the player's current key).
     */
    default void ensureKeyMapping(String translationKey, String key) {
        throw new UnsupportedOperationException("key mappings");
    }

    /** The vanilla key currently bound to the mapping, or null when there is none. */
    default String currentKey(String translationKey) {
        return null;
    }

    /**
     * Moves the mapping named {@code translationKey} onto {@code key}, in a
     * way that survives a restart: a default the package changed must not be
     * resurrected from the saved options on the next start and mistaken for
     * the player's own choice.
     */
    default void rebindKeyMapping(String translationKey, String key) {
        throw new UnsupportedOperationException("key mappings");
    }

    /**
     * Delivers the mapping's presses to {@code handler}. With {@code on}
     * {@code keypress} every vanilla click fires (repeats while held); with
     * {@code keydown} / {@code keyup} only the raw edge fires, and only
     * while every key in {@code modifiers} is held.
     */
    default void attachKeyHandler(String translationKey, Consumer<KeyPress> handler,
                                  String on, List<String> modifiers) {
    }

    /** Detaches the handler of one binding; the mapping stays where the player left it. */
    default void releaseKeyHandler(String translationKey) {
    }

    /**
     * Gives the mapping the label the controls menu shows for it (empty
     * when the package named none — the host falls back to the binding id).
     */
    default void labelKeyMapping(String translationKey, String label) {
    }

    /**
     * Feeds one raw keyboard edge to the bindings attached to
     * {@code keydown} / {@code keyup} (the host's key listener, after the
     * cancellable key:press verdict). Bindings on other edges, on other
     * keys, or whose modifiers are not all held stay silent.
     */
    default void fireRawKey(String keyName, int keyCode, boolean down) {
    }

    /** Registers a sink for mouse wheel scroll events (positive = up). */
    void onScroll(Consumer<Double> sink);

    /**
     * Injects one raw key state (down/up) as if the user pressed it.
     * {@code keyName} uses the vanilla translation-key form.
     */
    default void injectKey(String keyName, boolean down) {
        throw new UnsupportedOperationException("input injection");
    }

    /**
     * Injects one keybind state (down/up) by bind name ({@code key.use} and
     * friends), as if the user pressed the bound input.
     */
    default void injectBind(String bindName, boolean down) {
        throw new UnsupportedOperationException("input injection");
    }

    /**
     * Registers the cancellable key-press event dispatch sink (the event
     * wiring). The sink returns true when a sync subscriber canceled the
     * edge.
     */
    default void onKeyPress(java.util.function.Function<KeyPressEdge, Boolean> sink) {
    }

    /**
     * Fires one raw keyboard edge into the event sink; returns the cancel
     * verdict (true = a sync subscriber canceled the key).
     */
    default boolean fireKeyPress(KeyPressEdge edge) {
        return false;
    }

    /** Returns whether the vanilla keybind is currently held down. */
    default boolean bindDown(String bindName) {
        return false;
    }

    /** Returns the vanilla keybind rows in registration order. */
    default java.util.List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds() {
        return java.util.List.of();
    }

    /** Rebinds one vanilla keybind to the key description ({@code key.keyboard.w}). */
    default void setBind(String bindName, String keyName) {
        throw new UnsupportedOperationException("bind reassignment");
    }
}
