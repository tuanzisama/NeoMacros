package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

import java.util.List;

/**
 * One package as the panel sees it: identity from the manifest, live state
 * from the module manager, how it relates to the 0.9 package model, and the
 * current located error if any. A package is always addressed by its
 * {@code package_id}; the bare name only labels it.
 *
 * @param id          the package id (the same value as {@code packageId})
 * @param packageId   the globally unique package id {@code author.name}
 * @param name        the manifest name
 * @param version     the manifest version
 * @param author      the manifest author
 * @param lifecycle   when the host loads the package
 * @param enabled     whether the host may load the package on its own
 * @param running     whether the package is currently loaded
 * @param compat      how the package relates to the current model
 * @param legacy      what the old manifest declared; {@code null} for a current package
 * @param permissions the declared capabilities
 * @param keywords    the manifest keywords (marketplace and sidebar filters)
 * @param triggers    what the package registered at runtime (names only)
 * @param error       the current located error, {@code null} when none
 */
public record MacroView(
        String id,
        String packageId,
        String name,
        String version,
        String author,
        MacroLifecycle lifecycle,
        boolean enabled,
        boolean running,
        MacroCompat compat,
        @NmNullable LegacyView legacy,
        List<String> permissions,
        List<String> keywords,
        TriggerSummary triggers,
        @NmNullable LocatedError error) {

    /**
     * What a pre-0.9 manifest declared, beyond identity. Only the fields of
     * its kind carry values; the others are empty or {@code null}.
     *
     * @param kind       the old macro type: keypress, event, or services
     * @param on         the keypress edge (keydown / keyup / keypress)
     * @param key        the suggested key in vanilla key-name form, {@code null} when undeclared
     * @param modifiers  the modifiers the keypress required
     * @param events     the event names the old host auto-subscribed
     * @param autostart  the services autostart hint, {@code null} when undeclared (meaning true)
     */
    public record LegacyView(
            String kind,
            @NmNullable String on,
            @NmNullable String key,
            List<String> modifiers,
            List<String> events,
            @NmNullable Boolean autostart) {
    }

    /**
     * The runtime registration summary: the names of the key bindings, the
     * event patterns, the client commands, and the lifecycle hooks the
     * package holds right now. Empty while the package is not running
     * (the hooks and the remembered key bindings excepted).
     *
     * @param keybindings binding names ({@code <package_id>/<name>})
     * @param events      subscribed event patterns
     * @param commands    registered client command names
     * @param hooks       exported lifecycle hooks
     */
    public record TriggerSummary(
            List<String> keybindings,
            List<String> events,
            List<String> commands,
            List<String> hooks) {

        /** An empty summary (a package that is not running). */
        public static final TriggerSummary EMPTY =
                new TriggerSummary(List.of(), List.of(), List.of(), List.of());
    }
}
