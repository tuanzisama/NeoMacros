package ink.tuanzi.neomacros.core.marketplace;

import ink.tuanzi.neomacros.core.update.ChannelVersions;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SemVer comparison and Minecraft / NeoMacros compatibility evaluation for
 * marketplace script versions.
 */
public final class ScriptVersionCompat {

    private static final Pattern SEMVER = Pattern.compile(
            "^v?(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:-([0-9A-Za-z.-]+))?(?:\\+.*)?$");

    /** Overall compatibility classification for a script version against the running client. */
    public enum Status {
        COMPATIBLE,
        INCOMPATIBLE_MOD,
        INCOMPATIBLE_MC,
        UNKNOWN
    }

    /** Compatibility outcome with a human-readable diagnostic when incompatible. */
    public record Result(Status status, String reason) {
        public static final Result OK = new Result(Status.COMPATIBLE, "");
        public static final Result UNKNOWN_RES = new Result(Status.UNKNOWN, "");

        public String code() {
            return status.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private ScriptVersionCompat() {
    }

    /**
     * Compares two version strings (SemVer-aware; release beats prerelease on
     * equal {@code X.Y.Z}; falls back to lexicographical comparison when not
     * numeric).
     */
    public static int compareVersions(String a, String b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        Matcher ma = SEMVER.matcher(a.trim());
        Matcher mb = SEMVER.matcher(b.trim());
        if (!ma.matches() || !mb.matches()) {
            return a.trim().compareToIgnoreCase(b.trim());
        }
        int cmp = Integer.compare(parseGroup(ma.group(1)), parseGroup(mb.group(1)));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(parseGroup(ma.group(2)), parseGroup(mb.group(2)));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(parseGroup(ma.group(3)), parseGroup(mb.group(3)));
        if (cmp != 0) {
            return cmp;
        }
        String pa = ma.group(4);
        String pb = mb.group(4);
        if (pa == null && pb == null) {
            return 0;
        }
        if (pa == null) {
            return 1; // stable > prerelease
        }
        if (pb == null) {
            return -1;
        }
        String[] sa = pa.split("\\.");
        String[] sb = pb.split("\\.");
        int len = Math.min(sa.length, sb.length);
        for (int i = 0; i < len; i++) {
            int segCmp = compareSegment(sa[i], sb[i]);
            if (segCmp != 0) {
                return segCmp;
            }
        }
        return Integer.compare(sa.length, sb.length);
    }

    /** Returns whether {@code candidate} is strictly newer than {@code installed}. */
    public static boolean isNewer(String candidate, String installed) {
        if (candidate == null || candidate.isBlank() || installed == null || installed.isBlank()) {
            return false;
        }
        return compareVersions(candidate, installed) > 0;
    }

    /**
     * Evaluates compatibility of one marketplace version against the running
     * NeoMacros mod version and Minecraft game version.
     */
    public static Result evaluate(String minModVersion, List<String> mcVersions,
                                  String runningModVersion, String runningMcVersion) {
        if (minModVersion != null && !minModVersion.isBlank()) {
            String effectiveMod = extractBaseModVersion(runningModVersion);
            if (effectiveMod == null) {
                return Result.UNKNOWN_RES;
            }
            if (compareVersions(effectiveMod, minModVersion) < 0) {
                return new Result(Status.INCOMPATIBLE_MOD,
                        "Requires NeoMacros >= " + minModVersion + " (running " + runningModVersion + ")");
            }
        }
        if (mcVersions != null && !mcVersions.isEmpty()) {
            if (runningMcVersion == null || runningMcVersion.isBlank()) {
                return Result.UNKNOWN_RES;
            }
            boolean matched = false;
            for (String pattern : mcVersions) {
                if (matchesMcVersion(pattern, runningMcVersion)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return new Result(Status.INCOMPATIBLE_MC,
                        "Targets Minecraft " + String.join(", ", mcVersions)
                                + " (running " + runningMcVersion + ")");
            }
        }
        return Result.OK;
    }

    private static String extractBaseModVersion(String runningModVersion) {
        if (runningModVersion == null || runningModVersion.isBlank()) {
            return null;
        }
        ChannelVersions.Version parsed = ChannelVersions.parse(runningModVersion);
        if (parsed != null) {
            return parsed.base();
        }
        Matcher m = SEMVER.matcher(runningModVersion.trim());
        if (m.matches()) {
            return parseGroup(m.group(1)) + "." + parseGroup(m.group(2)) + "." + parseGroup(m.group(3));
        }
        return null;
    }

    private static boolean matchesMcVersion(String pattern, String running) {
        if (pattern == null || pattern.isBlank()) {
            return false;
        }
        String p = pattern.trim();
        String r = running.trim();
        if ("*".equals(p) || p.equals(r)) {
            return true;
        }
        if (p.endsWith(".*")) {
            String prefix = p.substring(0, p.length() - 1); // keep trailing dot
            return r.startsWith(prefix) || r.equals(p.substring(0, p.length() - 2));
        }
        if (p.endsWith(".x") || p.endsWith(".X")) {
            String prefix = p.substring(0, p.length() - 1);
            return r.startsWith(prefix) || r.equals(p.substring(0, p.length() - 2));
        }
        if (p.endsWith(".")) {
            return r.startsWith(p);
        }
        return false;
    }

    private static int parseGroup(String g) {
        return g == null || g.isEmpty() ? 0 : Integer.parseInt(g);
    }

    private static int compareSegment(String a, String b) {
        boolean numA = isDigits(a);
        boolean numB = isDigits(b);
        if (numA && numB) {
            return Long.compare(Long.parseLong(a), Long.parseLong(b));
        }
        if (numA != numB) {
            return numA ? -1 : 1; // SemVer: numeric identifiers have lower precedence than non-numeric
        }
        return a.compareTo(b);
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty() || s.length() > 18) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
