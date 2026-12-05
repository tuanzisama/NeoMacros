package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.config.CoreOptions;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The version table persisted in the {@code core} section of the config
 * ({@code packageVersions}): which manifest version of each package last
 * loaded successfully. Every change is saved at once.
 */
public final class ConfigVersionTable implements VersionTable {

    private final CoreOptions options;
    private final Runnable onChange;

    /** Creates the table over the config section; {@code onChange} persists it. */
    public ConfigVersionTable(CoreOptions options, Runnable onChange) {
        this.options = options;
        this.onChange = onChange;
    }

    @Override
    public String recorded(String packageId) {
        return options.packageVersions.get(packageId);
    }

    @Override
    public void record(String packageId, String version) {
        if (version.equals(options.packageVersions.get(packageId))) {
            return;
        }
        options.packageVersions = copyWith(options.packageVersions, packageId, version);
        onChange.run();
    }

    @Override
    public void forget(String packageId) {
        if (!options.packageVersions.containsKey(packageId)) {
            return;
        }
        Map<String, String> next = new LinkedHashMap<>(options.packageVersions);
        next.remove(packageId);
        options.packageVersions = next;
        onChange.run();
    }

    /** A copy-on-write replacement, so readers on other threads keep seeing a whole map. */
    private static Map<String, String> copyWith(Map<String, String> table, String packageId, String version) {
        Map<String, String> next = new LinkedHashMap<>(table);
        next.put(packageId, version);
        return next;
    }
}
