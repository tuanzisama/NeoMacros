package ink.tuanzi.neomacros.port.model;

import java.util.List;
import java.util.Objects;

/**
 * One key binding delivered to a package.
 *
 * @param event     {@code keypress} (vanilla click semantics, repeats while held) or a raw {@code keydown} / {@code keyup} edge
 * @param key       the vanilla key name of the bound key ({@code key.keyboard.j})
 * @param code      the raw key code
 * @param clicks    the press count of a {@code keypress} edge
 * @param modifiers the modifiers held at that moment ({@code ctrl}, {@code shift}, {@code alt})
 */
public record KeyPress(String event, String key, int code, int clicks, List<String> modifiers) {

    public KeyPress {
        Objects.requireNonNull(event, "event cannot be null");
        Objects.requireNonNull(key, "key cannot be null");
        modifiers = modifiers == null ? List.of() : List.copyOf(modifiers);
    }
}
