package ink.tuanzi.neomacros.core.module;

import java.util.List;
import java.util.Locale;

/**
 * The identity and load timing of one module as the host sees it: the
 * package id is the runtime key every per-module table is keyed by (the
 * loaded table, enable state, storage, commands), while the bare name is
 * only a display label that needs to be unique within its author.
 *
 * @param packageId   the runtime key: the globally unique {@code <author>.<name>} package id
 * @param name        the display name from the manifest
 * @param version     script version string
 * @param lifecycle   when the module loads
 * @param permissions declared capabilities (unknown names kept verbatim for the trust gate to reject)
 */
public record ScriptMeta(String packageId, String name, String version, Lifecycle lifecycle,
                         List<String> permissions) {

    /** The runtime key of this module: its package id. */
    public String id() {
        return packageId;
    }

    /** Load timing of one script. */
    public enum Lifecycle {
        /** Loaded once at game start. */
        ALWAYS,
        /** Loaded when a world session opens, unloaded when it closes. */
        WORLD,
        /** Loaded only by explicit command. */
        MANUAL;

        /** Parses a manifest lifecycle value, defaulting to WORLD when absent. */
        public static Lifecycle parse(Object value, java.util.function.Consumer<String> warn) {
            if (value == null) {
                return WORLD;
            }
            try {
                return valueOf(String.valueOf(value).trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                warn.accept("unknown lifecycle '" + value + "', using 'world'");
                return WORLD;
            }
        }
    }
}
