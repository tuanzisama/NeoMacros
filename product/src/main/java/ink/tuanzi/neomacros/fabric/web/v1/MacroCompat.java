package ink.tuanzi.neomacros.fabric.web.v1;

/**
 * How a package relates to the current package model. Only {@code ok}
 * packages load; the other two wait for a migration.
 */
public enum MacroCompat {
    /** A current package. */
    ok,
    /**
     * The manifest predates 0.9 (a {@code neomacro.yml}, or old behavior
     * fields in the JSON): discovery lists it and never loads it.
     */
    legacy_manifest,
    /**
     * The manifest is current but the entry still exports {@code startup} or
     * {@code dispose}: every load is rejected.
     */
    legacy_startup
}
