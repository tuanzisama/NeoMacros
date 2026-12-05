package ink.tuanzi.neomacros.core.module;

/** How one discovered package relates to the 0.9 package model. */
public enum PackageCompat {
    /** A current package: strict {@code neomacro.json}, lifecycle hooks. */
    OK,
    /** The manifest predates 0.9 ({@code neomacro.yml}, or old behavior fields in a JSON manifest). */
    LEGACY_MANIFEST,
    /** The manifest is current but the entry still exports {@code startup} or {@code dispose}. */
    LEGACY_STARTUP
}
