package ink.tuanzi.neomacros.core.module;

/**
 * The lifecycle hooks a package entry may export. All of them are optional;
 * the host only looks for them on the module it loads itself, never on a
 * module another package imports. Two groups, told apart by how the host
 * waits:
 *
 * <ul>
 *   <li>{@link #ON_INSTALL} and {@link #ON_UPDATE} are gates: the host waits
 *       for the returned promise, and a failure (or a timeout) fails the load.</li>
 *   <li>the others are notifications: the host calls them and moves on, and
 *       a rejection is recorded as a runtime error of the package.</li>
 * </ul>
 */
public enum LifecycleHook {
    /** First install: no version of this package has been recorded yet. */
    ON_INSTALL("onInstall"),
    /** The recorded version differs from the manifest's; the argument is the recorded version. */
    ON_UPDATE("onUpdate"),
    /** Activation: called after the entry finished evaluating, on every load. */
    ON_LOAD("onLoad"),
    /** A world session opened while the package stays loaded. */
    ON_WORLD_JOIN("onWorldJoin"),
    /** The world session is about to close while the package stays loaded. */
    ON_WORLD_LEAVE("onWorldLeave"),
    /** Unloading starts, before the host releases what the package registered. */
    ON_UNLOAD("onUnload");

    private final String export;

    LifecycleHook(String export) {
        this.export = export;
    }

    /** The exact export name the host matches. */
    public String export() {
        return export;
    }
}
