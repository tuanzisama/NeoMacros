package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

import java.util.List;

/**
 * One key binding of the keybind registry: what a package registered with
 * {@code neo.input.bindKey}, remembered across sessions so the vanilla
 * controls menu can restore the player's own key.
 *
 * @param id        the stable binding id {@code <package_id>/<name>}
 * @param packageId the owning package id
 * @param name      the binding name inside the package
 * @param key       the key the binding currently holds (vanilla key name)
 * @param on        the edge: keypress, keydown, or keyup
 * @param modifiers the required modifiers (ctrl, shift, alt)
 * @param label     the label shown in the controls menu, null when none
 * @param attached  whether the handler is on right now (the package is
 *                  loaded and the binding registered again)
 */
public record KeybindingView(
        String id,
        String packageId,
        String name,
        String key,
        String on,
        List<String> modifiers,
        @NmDesc("The controls-menu label, null when none") @NmNullable String label,
        boolean attached) {
}
