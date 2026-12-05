package ink.tuanzi.neomacros.core.module;

/**
 * The record of which manifest version of each package last loaded
 * successfully. The host compares it by string equality — a downgrade or a
 * changed build suffix triggers {@code onUpdate} just like an upgrade — and
 * writes it only when it changed, so hot reloads never rewrite the config
 * file. A package that fails its {@code onInstall} or {@code onUpdate} gate
 * leaves the record untouched, so the next load retries.
 */
public interface VersionTable {

    /** The version recorded for {@code packageId}, or null when none is. */
    String recorded(String packageId);

    /** Records {@code version} as the last successfully loaded version of {@code packageId}. */
    void record(String packageId, String version);

    /** Forgets {@code packageId} (its package was removed). */
    void forget(String packageId);

    /** An in-memory table (bare harnesses and tests). */
    static VersionTable inMemory() {
        return new VersionTable() {
            private final java.util.Map<String, String> versions =
                    new java.util.concurrent.ConcurrentHashMap<>();

            @Override
            public String recorded(String packageId) {
                return versions.get(packageId);
            }

            @Override
            public void record(String packageId, String version) {
                versions.put(packageId, version);
            }

            @Override
            public void forget(String packageId) {
                versions.remove(packageId);
            }
        };
    }
}
