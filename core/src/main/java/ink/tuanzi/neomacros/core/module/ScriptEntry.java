package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyFacts;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;

import java.nio.file.Path;

/**
 * One discovered package folder: its folder, the manifest, and the resolved
 * entry file. Discovery produces these; loading consumes the current ones.
 *
 * <p>A package that predates 0.9 still gets an entry so the lists can show
 * it: {@link #legacy} then carries what its old manifest declared and
 * {@link #manifest} only the identity (plus the lifecycle the old runtime
 * would have applied). Such an entry is never loaded — it waits for
 * migration.</p>
 *
 * @param folder    the package folder directly below the macros root
 * @param manifest  the parsed declaration; identity-only for a legacy package
 * @param legacy    the old-format facts, or null for a current package
 * @param entryFile the entry module (the manifest {@code main}, else {@code index.js})
 */
public record ScriptEntry(Path folder, MacroManifest manifest, LegacyFacts legacy, Path entryFile) {

    /** The globally unique package identity ({@code <author>.<name>}). */
    public String packageId() {
        return manifest.packageId();
    }

    /** The runtime key of this package: the {@code <package_id>} itself. */
    public String id() {
        return manifest.packageId();
    }

    /** The module metadata: identity, load timing, and declared capabilities. */
    public ScriptMeta meta() {
        return new ScriptMeta(manifest.packageId(), manifest.name(), manifest.version(),
                manifest.author(), manifest.lifecycleOrDefault(), manifest.permissions());
    }

    /** Whether the package predates 0.9 and must be migrated before it can load. */
    public boolean needsMigration() {
        return legacy != null;
    }

    /** The package's relation to the current model, as far as discovery can tell. */
    public PackageCompat compat() {
        return legacy == null ? PackageCompat.OK : PackageCompat.LEGACY_MANIFEST;
    }
}
