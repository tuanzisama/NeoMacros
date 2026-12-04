package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;

/**
 * The macro type-change request: one macro changing its declared category.
 * The manifest name (and with it the persisted autoload/keybinds state)
 * stays the same; the flat folder stays in place while the manifest's
 * {@code category} field and config block are rewritten.
 */
public record MoveMacroRequest(
        @NmDesc("The macro id (the package id; a bare name works too)") String from,
        @NmDesc("The target category: keypress, event, or services") String to) {
}
