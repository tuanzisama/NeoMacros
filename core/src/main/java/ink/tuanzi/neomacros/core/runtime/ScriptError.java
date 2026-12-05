package ink.tuanzi.neomacros.core.runtime;

/**
 * Failure raised by the script engine layer: carries optional source
 * location for the error presentation chain (chat summary and editor jump),
 * and an optional machine-readable {@link #code() code} for the failures
 * surfaces act on.
 */
public class ScriptError extends RuntimeException {

    /** The entry exports {@code startup} or {@code dispose}: the package predates lifecycle hooks. */
    public static final String LEGACY_STARTUP = "legacy_startup";

    /** The package's manifest predates 0.9; it must be migrated before it can load. */
    public static final String NEEDS_MIGRATION = "needs_migration";

    /** A lifecycle hook failed or did not settle in time. */
    public static final String HOOK_FAILED = "hook_failed";

    /** A declared dependency is not installed (or is not a current package). */
    public static final String DEPENDENCY_MISSING = "dependency_missing";

    /** A declared dependency is installed but its version does not satisfy the declared range. */
    public static final String DEPENDENCY_VERSION = "dependency_version";

    /** The dependency closure is deeper than the host resolves. */
    public static final String DEPENDENCY_DEPTH = "dependency_depth";

    private final String sourceName;
    private final Integer line;
    private final Integer column;
    private final String code;

    /** Creates a script error without source location. */
    public ScriptError(String message) {
        this(message, null, null, null, null, null);
    }

    /** Creates a script error wrapping an engine exception. */
    public ScriptError(String message, Throwable cause) {
        this(message, cause, null, null, null, null);
    }

    /** Creates a script error with full source location. */
    public ScriptError(String message, Throwable cause, String sourceName, Integer line, Integer column) {
        this(message, cause, sourceName, line, column, null);
    }

    /** Creates a script error with source location and a machine-readable code. */
    public ScriptError(String message, Throwable cause, String sourceName, Integer line, Integer column,
                       String code) {
        super(message, cause);
        this.sourceName = sourceName;
        this.line = line;
        this.column = column;
        this.code = code;
    }

    /** Source file the error originated from, or null when unknown. */
    public String getSourceName() {
        return sourceName;
    }

    /** 1-based line number, or null when unknown. */
    public Integer getLine() {
        return line;
    }

    /** 1-based column number, or null when unknown. */
    public Integer getColumn() {
        return column;
    }

    /** The machine-readable failure kind ({@code legacy_startup}, {@code needs_migration}, ...), or null. */
    public String code() {
        return code;
    }
}
