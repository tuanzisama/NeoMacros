package ink.tuanzi.neomacros.core.module;

import java.util.List;

/**
 * The identity and load timing of one package as the host sees it: the
 * package id is the runtime key every per-package table is keyed by (the
 * loaded table, activation state, storage, commands), while the bare name is
 * only a display label that needs to be unique within its author.
 *
 * @param packageId   the runtime key: the globally unique {@code <author>.<name>} package id
 * @param name        the display name from the manifest
 * @param version     the manifest version string
 * @param author      the author slug from the manifest
 * @param lifecycle   when the host loads the package
 * @param permissions declared capabilities (unknown names kept verbatim for the trust gate to reject)
 */
public record ScriptMeta(String packageId, String name, String version, String author,
                         Lifecycle lifecycle, List<String> permissions) {

    /** The runtime key of this package: its package id. */
    public String id() {
        return packageId;
    }

    /** Load timing of one package. */
    public enum Lifecycle {
        /** Loaded once at game start, unloaded when the game quits. */
        ALWAYS,
        /** Loaded when a world session opens, unloaded when it closes. */
        WORLD,
        /** Loaded only by an explicit start; stays loaded across worlds until stopped. */
        MANUAL;

        /** The lowercase wire token ({@code always} / {@code world} / {@code manual}). */
        public String token() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
