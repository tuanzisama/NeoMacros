package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

import java.util.List;

/**
 * One script as the panel sees it: identity from the manifest, live state
 * from the module manager, and the current located error if any.
 *
 * @param id          the unique id (the {@code package_id} itself)
 * @param packageId   the globally unique package id {@code author.name}
 * @param category    the declared script type (keypress/event/services)
 * @param name        the manifest name
 * @param version     the manifest version
 * @param author      the manifest author
 * @param lifecycle   the effective load timing
 * @param enabled     the persisted autoload intent
 * @param running     whether the module is currently loaded
 * @param key         the effective key binding, null when unbound
 * @param on          the declared trigger definitions (keypress edge or event names)
 * @param modifiers   the required keypress modifiers, empty when none
 * @param permissions the declared capabilities
 * @param error       the current located error, null when none
 */
public record MacroView(
        String id,
        String packageId,
        MacroCategory category,
        String name,
        String version,
        String author,
        MacroLifecycle lifecycle,
        boolean enabled,
        boolean running,
        @NmNullable String key,
        List<String> on,
        List<String> modifiers,
        List<String> permissions,
        @NmNullable LocatedError error) {
}
