package ink.tuanzi.neomacros.core.version;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One semantic version ({@code major.minor.patch[-prerelease][+build]}),
 * ordered by the semantic versioning specification: the core numerically,
 * then the prerelease identifier by identifier (numeric identifiers
 * numerically and below alphanumeric ones, a shorter identifier list below a
 * longer one with the same prefix). Build metadata is kept for display and
 * ignored by {@link #compareTo(Semver)}.
 */
public final class Semver implements Comparable<Semver> {

    /** The full-version grammar: no leading zeros, dot-separated identifiers. */
    private static final Pattern VERSION = Pattern.compile(
            "^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)"
                    + "(?:-((?:0|[1-9]\\d*|\\d*[A-Za-z-][0-9A-Za-z-]*)(?:\\.(?:0|[1-9]\\d*|\\d*[A-Za-z-][0-9A-Za-z-]*))*))?"
                    + "(?:\\+([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?$");

    private final int major;
    private final int minor;
    private final int patch;
    private final List<String> prerelease;
    private final String build;
    private final String text;

    private Semver(int major, int minor, int patch, List<String> prerelease, String build) {
        this.major = major;
        this.minor = minor;
        this.patch = patch;
        this.prerelease = prerelease;
        this.build = build;
        this.text = major + "." + minor + "." + patch
                + (prerelease.isEmpty() ? "" : "-" + String.join(".", prerelease))
                + (build.isEmpty() ? "" : "+" + build);
    }

    /** Builds a version from its parts (no prerelease, no build). */
    public static Semver of(int major, int minor, int patch) {
        return new Semver(major, minor, patch, List.of(), "");
    }

    /** The same core with {@code prerelease} (dot-separated identifiers, or empty). */
    public Semver withPrerelease(String prerelease) {
        if (prerelease == null || prerelease.isEmpty()) {
            return this;
        }
        List<String> identifiers = new ArrayList<>();
        for (String identifier : prerelease.replaceFirst("^-", "").split("\\.")) {
            identifiers.add(identifier);
        }
        return new Semver(major, minor, patch, List.copyOf(identifiers), "");
    }

    /**
     * Parses one version string; throws {@link IllegalArgumentException}
     * naming the offending text when it is not a semantic version.
     */
    public static Semver parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("missing version");
        }
        String trimmed = text.trim();
        Matcher m = VERSION.matcher(trimmed);
        if (!m.matches()) {
            throw new IllegalArgumentException("'" + trimmed + "' is not a valid semver version"
                    + " (major.minor.patch[-prerelease][+build])");
        }
        List<String> prerelease = new ArrayList<>();
        if (m.group(4) != null) {
            for (String identifier : m.group(4).split("\\.")) {
                prerelease.add(identifier);
            }
        }
        return new Semver(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)), List.copyOf(prerelease),
                m.group(5) == null ? "" : m.group(5));
    }

    public int major() {
        return major;
    }

    public int minor() {
        return minor;
    }

    public int patch() {
        return patch;
    }

    /** The prerelease identifiers; empty for a release version. */
    public List<String> prerelease() {
        return prerelease;
    }

    public boolean isPrerelease() {
        return !prerelease.isEmpty();
    }

    /** The build metadata; empty when absent. */
    public String build() {
        return build;
    }

    /** {@code major.minor.patch}. */
    public String core() {
        return major + "." + minor + "." + patch;
    }

    /** Whether both versions share the same {@code major.minor.patch}. */
    public boolean sameCore(Semver other) {
        return major == other.major && minor == other.minor && patch == other.patch;
    }

    @Override
    public int compareTo(Semver other) {
        int cmp = Integer.compare(major, other.major);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(minor, other.minor);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(patch, other.patch);
        if (cmp != 0) {
            return cmp;
        }
        return comparePrerelease(prerelease, other.prerelease);
    }

    /** Spec order: no prerelease above any; numeric identifiers below alphanumeric. */
    private static int comparePrerelease(List<String> left, List<String> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return left.isEmpty() == right.isEmpty() ? 0 : (left.isEmpty() ? 1 : -1);
        }
        int shared = Math.min(left.size(), right.size());
        for (int i = 0; i < shared; i++) {
            String a = left.get(i);
            String b = right.get(i);
            boolean numericA = isNumeric(a);
            boolean numericB = isNumeric(b);
            if (numericA && numericB) {
                int cmp = compareNumeric(a, b);
                if (cmp != 0) {
                    return cmp;
                }
            } else if (numericA != numericB) {
                return numericA ? -1 : 1;
            } else {
                int cmp = a.compareTo(b);
                if (cmp != 0) {
                    return cmp;
                }
            }
        }
        return Integer.compare(left.size(), right.size());
    }

    private static boolean isNumeric(String identifier) {
        for (int i = 0; i < identifier.length(); i++) {
            if (!Character.isDigit(identifier.charAt(i))) {
                return false;
            }
        }
        return !identifier.isEmpty();
    }

    /** Numeric comparison of unsigned integers of any length. */
    private static int compareNumeric(String a, String b) {
        String ta = stripLeadingZeros(a);
        String tb = stripLeadingZeros(b);
        if (ta.length() != tb.length()) {
            return Integer.compare(ta.length(), tb.length());
        }
        for (int i = 0; i < ta.length(); i++) {
            char ca = ta.charAt(i);
            char cb = tb.charAt(i);
            if (ca != cb) {
                return Character.compare(ca, cb);
            }
        }
        return 0;
    }

    private static String stripLeadingZeros(String value) {
        int start = 0;
        while (start < value.length() - 1 && value.charAt(start) == '0') {
            start++;
        }
        return value.substring(start);
    }

    @Override
    public String toString() {
        return text;
    }
}
