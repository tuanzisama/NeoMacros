package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.config.CoreOptions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The activation table: which packages the host may load, and why one is
 * off. The state lives in the {@code core} config section (the enable flag
 * and the reason beside it) and every change is persisted at once.
 *
 * <p>A package is active unless it was switched off — by the user, or
 * because it is installed only as someone's dependency. Both kinds are off
 * in the same way: the host never loads them on its own.</p>
 */
public final class ActivationTable {

    /** The package was switched off by the user. */
    public static final String USER = "user";

    /** The package is installed only as a dependency and was never asked to run. */
    public static final String DEPENDENCY = "dependency";

    private final CoreOptions options;
    private final Runnable onChange;

    /** Creates the table over the config section; {@code onChange} persists it. */
    public ActivationTable(CoreOptions options, Runnable onChange) {
        this.options = options;
        this.onChange = onChange;
    }

    /** Whether the host may load {@code packageId} on its own. */
    public boolean isActive(String packageId) {
        return options.autoload.getOrDefault(packageId, true);
    }

    /** Why the package is off ({@code user} / {@code dependency}); empty while it is active or never switched off. */
    public Optional<String> reason(String packageId) {
        return Optional.ofNullable(options.deactivatedBy.get(packageId));
    }

    /** Switches the package on and forgets why it was off. */
    public void activate(String packageId) {
        Boolean before = options.autoload.get(packageId);
        String reasonBefore = options.deactivatedBy.get(packageId);
        if (!Boolean.FALSE.equals(before) && reasonBefore == null) {
            return;
        }
        options.autoload = mutable(options.autoload, packageId, true);
        options.deactivatedBy = without(options.deactivatedBy, packageId);
        onChange.run();
    }

    /** Switches the package off, remembering {@code reason}. */
    public void deactivate(String packageId, String reason) {
        boolean changed = !Boolean.FALSE.equals(options.autoload.get(packageId))
                || !reason.equals(options.deactivatedBy.get(packageId));
        if (!changed) {
            return;
        }
        options.autoload = mutable(options.autoload, packageId, false);
        options.deactivatedBy = mutable(options.deactivatedBy, packageId, reason);
        onChange.run();
    }

    /** Forgets the package entirely (it was deleted). */
    public void forget(String packageId) {
        if (!options.autoload.containsKey(packageId) && !options.deactivatedBy.containsKey(packageId)) {
            return;
        }
        options.autoload = without(options.autoload, packageId);
        options.deactivatedBy = without(options.deactivatedBy, packageId);
        onChange.run();
    }

    /**
     * A copy-on-write replacement of the table with {@code packageId} set to
     * {@code value}; readers on other threads keep seeing a whole map.
     */
    private static <V> Map<String, V> mutable(Map<String, V> table, String packageId, V value) {
        Map<String, V> next = new LinkedHashMap<>(table);
        next.put(packageId, value);
        return next;
    }

    private static <V> Map<String, V> without(Map<String, V> table, String packageId) {
        if (!table.containsKey(packageId)) {
            return table;
        }
        Map<String, V> next = new LinkedHashMap<>(table);
        next.remove(packageId);
        return next;
    }
}
