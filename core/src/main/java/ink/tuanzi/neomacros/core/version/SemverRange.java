package ink.tuanzi.neomacros.core.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An npm-style version range ({@code ^1.2.0}, {@code ~1.2}, {@code >=1.0.0 <2.0.0},
 * {@code 1.x}, {@code 1.2.3 - 2.3.4}, {@code ^1.0.0 || ^2.0.0}, {@code *}),
 * normalized to a disjunction of comparator sets (whitespace is AND,
 * {@code ||} is OR).
 *
 * <p>Prerelease rule, matching node-semver: a prerelease version only
 * satisfies a set when one of its comparators carries a prerelease of the
 * same {@code major.minor.patch}. {@code ^1.0.0} therefore rejects
 * {@code 1.5.0-beta.1} while {@code ^1.0.0-alpha} accepts {@code 1.0.0-beta}.</p>
 */
public final class SemverRange {

    /** The syntax an error message points authors at. */
    private static final String SYNTAX = "npm semver: ^1.2.0, ~1.2, >=1.0.0 <2.0.0, 1.x, *";

    /** One bound of a comparator set; a null version imposes nothing. */
    record Bound(String op, Semver version) {

        static final Bound ANY = new Bound("*", null);

        boolean hasPrerelease() {
            return version != null && version.isPrerelease();
        }

        boolean accepts(Semver candidate) {
            if (version == null) {
                return true;
            }
            int cmp = candidate.compareTo(version);
            return switch (op) {
                case ">=" -> cmp >= 0;
                case ">" -> cmp > 0;
                case "<=" -> cmp <= 0;
                case "<" -> cmp < 0;
                case "=" -> cmp == 0;
                default -> throw new IllegalStateException("unknown comparator " + op);
            };
        }
    }

    /** One alternative of the range: every bound must accept. */
    record ComparatorSet(List<Bound> bounds) {

        boolean accepts(Semver candidate) {
            for (Bound bound : bounds) {
                if (!bound.accepts(candidate)) {
                    return false;
                }
            }
            if (!candidate.isPrerelease()) {
                return true;
            }
            // A prerelease only passes a set that explicitly targets its core.
            for (Bound bound : bounds) {
                if (bound.hasPrerelease() && bound.version.sameCore(candidate)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The separator of a hyphen range: {@code 1.2.3 - 2.3.4}. */
    private static final Pattern HYPHEN = Pattern.compile("\\s+-\\s+");

    /** Tolerated whitespace between an operator and its version. */
    private static final Pattern OPERATOR_SPACE =
            Pattern.compile("(<=|>=|<|>|=|\\^|~>?)\\s+(?=v?[0-9xX*])");

    /**
     * One comparator token: an optional operator, then a possibly partial
     * version ({@code x} and {@code *} stand for "anything") with an
     * optional prerelease and build.
     */
    private static final Pattern COMPARATOR = Pattern.compile(
            "^(<=|>=|<|>|=|\\^|~>?)?"
                    + "v?([0-9]+|x|X|\\*)(?:\\.([0-9]+|x|X|\\*))?(?:\\.([0-9]+|x|X|\\*))?"
                    + "(?:-((?:0|[1-9]\\d*|\\d*[A-Za-z-][0-9A-Za-z-]*)(?:\\.(?:0|[1-9]\\d*|\\d*[A-Za-z-][0-9A-Za-z-]*))*))?"
                    + "(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$");

    private static final ComparatorSet ANY_SET = new ComparatorSet(List.of(Bound.ANY));

    private final List<ComparatorSet> sets;
    private final String text;

    private SemverRange(List<ComparatorSet> sets, String text) {
        this.sets = sets;
        this.text = text;
    }

    /** Parses a range; throws {@link IllegalArgumentException} when it does not parse. */
    public static SemverRange parse(String text) {
        return parse(text, "'" + text + "'");
    }

    /**
     * Parses a range, naming {@code subject} in the error (callers that
     * report which manifest field was wrong pass a fuller subject).
     */
    public static SemverRange parse(String text, String subject) {
        if (text == null) {
            throw new IllegalArgumentException(subject + " is not a valid range (" + SYNTAX + ")");
        }
        List<ComparatorSet> sets = new ArrayList<>();
        // As in node-semver, an empty side of a disjunction means "any":
        // "^1.0.0 ||" and "|| ^1.0.0" are valid ranges.
        try {
            for (String alternative : text.trim().split("\\|\\|", -1)) {
                sets.add(parseSet(alternative.trim()));
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(subject + " is not a valid range (" + SYNTAX + ")", e);
        }
        return new SemverRange(List.copyOf(sets), text);
    }

    /** The range when it parses; empty otherwise. */
    public static Optional<SemverRange> tryParse(String text) {
        try {
            return Optional.of(parse(text));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static ComparatorSet parseSet(String set) {
        if (set.isEmpty() || set.equals("*") || set.equals("x") || set.equals("X")) {
            return ANY_SET;
        }
        if (HYPHEN.matcher(set).find()) {
            String[] sides = HYPHEN.split(set);
            if (sides.length != 2) {
                throw new IllegalArgumentException("malformed hyphen range");
            }
            return hyphenRange(sides[0], sides[1]);
        }
        List<Bound> bounds = new ArrayList<>();
        for (String token : OPERATOR_SPACE.matcher(set).replaceAll("$1").trim().split("\\s+")) {
            bounds.addAll(comparator(token));
        }
        return bounds.isEmpty() ? ANY_SET : new ComparatorSet(List.copyOf(bounds));
    }

    /** {@code low - high}: inclusive on both sides, partial ends widened. */
    private static ComparatorSet hyphenRange(String low, String high) {
        Parts left = Parts.of(low).plain(low);
        Parts right = Parts.of(high).plain(high);
        List<Bound> bounds = new ArrayList<>();
        bounds.add(new Bound(">=", left.core(true)));
        if (right.patch() != null) {
            bounds.add(new Bound("<=", right.core(true)));
        } else if (right.minor() != null) {
            bounds.add(new Bound("<", Semver.of(right.major(), right.minor() + 1, 0)));
        } else {
            bounds.add(new Bound("<", Semver.of(right.major() + 1, 0, 0)));
        }
        return new ComparatorSet(List.copyOf(bounds));
    }

    /**
     * The comparators one token desugars to, exactly as node-semver does:
     * {@code >1.2.3} is {@code >=1.2.4} and {@code >1.2} is {@code >=1.3.0}
     * (a partial steps to the next version, it does not fill with zeros),
     * {@code <=1.2} is {@code <1.3.0}, while {@code >1.2.3-alpha} keeps its
     * prerelease as the bound.
     */
    private static List<Bound> comparator(String token) {
        Parts parts = Parts.of(token);
        String op = parts.operator();
        Integer major = parts.major();
        if (major == null) {
            // A bare wildcard: only an exclusive bound can express "nothing".
            return List.of(op.equals(">") || op.equals("<")
                    ? new Bound("<", Semver.of(0, 0, 0)) : Bound.ANY);
        }
        int ma = major;
        Integer mi = parts.minor();
        Integer pa = parts.patch();
        boolean hasMinor = mi != null;
        boolean hasPatch = pa != null;
        boolean prerelease = !parts.prerelease().isEmpty();
        return switch (op) {
            case "", "=" -> hasMinor
                    ? (hasPatch ? List.of(new Bound("=", parts.core(true)))
                    : between(Semver.of(ma, mi, 0), Semver.of(ma, mi + 1, 0)))
                    : between(Semver.of(ma, 0, 0), Semver.of(ma + 1, 0, 0));
            case ">" -> !hasMinor || !hasPatch || !prerelease
                    ? List.of(new Bound(">=", !hasMinor ? Semver.of(ma + 1, 0, 0)
                    : !hasPatch ? Semver.of(ma, mi + 1, 0) : Semver.of(ma, mi, pa + 1)))
                    : List.of(new Bound(">", parts.core(true)));
            case ">=" -> List.of(new Bound(">=", !hasMinor ? Semver.of(ma, 0, 0)
                    : !hasPatch ? Semver.of(ma, mi, 0) : parts.core(true)));
            case "<" -> List.of(new Bound("<", !hasMinor ? Semver.of(ma, 0, 0)
                    : !hasPatch ? Semver.of(ma, mi, 0) : parts.core(true)));
            case "<=" -> List.of(!hasMinor ? new Bound("<", Semver.of(ma + 1, 0, 0))
                    : !hasPatch ? new Bound("<", Semver.of(ma, mi + 1, 0))
                    : new Bound("<=", parts.core(true)));
            case "~" -> !hasMinor
                    ? between(Semver.of(ma, 0, 0), Semver.of(ma + 1, 0, 0))
                    : between(!hasPatch ? Semver.of(ma, mi, 0) : parts.core(true),
                    Semver.of(ma, mi + 1, 0));
            case "^" -> caret(parts);
            default -> throw new IllegalArgumentException("unknown operator '" + op + "'");
        };
    }

    /**
     * The caret: the leftmost non-zero part stays. {@code ^1.2.3} and
     * {@code ^1.2.x} are the {@code 1.x} line, {@code ^0.2.3} the {@code 0.2.x}
     * line, {@code ^0.1} the {@code 0.1.x} line, {@code ^0.0.3} exactly
     * {@code 0.0.3}, and {@code ^0.0} the {@code 0.0.x} line.
     */
    private static List<Bound> caret(Parts parts) {
        int ma = parts.major();
        Integer mi = parts.minor();
        Integer pa = parts.patch();
        if (mi == null) {
            return between(Semver.of(ma, 0, 0), Semver.of(ma + 1, 0, 0));
        }
        if (pa == null) {
            return ma == 0
                    ? between(Semver.of(0, mi, 0), Semver.of(0, mi + 1, 0))
                    : between(Semver.of(ma, mi, 0), Semver.of(ma + 1, 0, 0));
        }
        if (ma > 0) {
            return between(parts.core(true), Semver.of(ma + 1, 0, 0));
        }
        return mi == 0 ? List.of(new Bound("=", parts.core(true)))
                : between(parts.core(true), Semver.of(0, mi + 1, 0));
    }

    private static List<Bound> between(Semver low, Semver high) {
        return List.of(new Bound(">=", low), new Bound("<", high));
    }

    private static Integer number(String value) {
        if (value == null || value.equals("x") || value.equals("X") || value.equals("*")) {
            return null;
        }
        return Integer.parseInt(value);
    }

    /**
     * The numeric parts of one comparator token; null means absent or
     * {@code x}. Rejects hyphen-range sides that carry an operator.
     */
    private record Parts(String operator, Integer major, Integer minor, Integer patch,
                         String prerelease) {

        static Parts of(String token) {
            Matcher m = COMPARATOR.matcher(token);
            if (!m.matches()) {
                throw new IllegalArgumentException("'" + token + "' does not parse");
            }
            String op = m.group(1) == null ? "" : m.group(1).replace("~>", "~");
            return new Parts(op, number(m.group(2)), number(m.group(3)), number(m.group(4)),
                    m.group(5) == null ? "" : m.group(5));
        }

        /** Rejects the token when it carries a comparator operator. */
        Parts plain(String token) {
            if (!operator.isEmpty()) {
                throw new IllegalArgumentException("'" + token + "' carries an operator");
            }
            return this;
        }

        /** The core as a full version (absent parts become zero), with or without prerelease. */
        Semver core(boolean withPrerelease) {
            return Semver.of(major, minor == null ? 0 : minor, patch == null ? 0 : patch)
                    .withPrerelease(withPrerelease ? prerelease : "");
        }
    }

    /** Whether {@code version} satisfies the range. */
    public boolean matches(Semver version) {
        for (ComparatorSet set : sets) {
            if (set.accepts(version)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code version} parses and satisfies the range. */
    public boolean matches(String version) {
        return matches(Semver.parse(version));
    }

    @Override
    public String toString() {
        return text;
    }
}
