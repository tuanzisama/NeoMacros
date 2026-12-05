package ink.tuanzi.neomacros.core.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The npm range grammar of the dependencies plan, one behavior per test.
 * Every expectation was checked against node-semver 7.8.6 itself (the
 * reference implementation the plan names), not against this class.
 */
class SemverRangeTest {

    private static boolean matches(String range, String version) {
        return SemverRange.parse(range).matches(version);
    }

    @Test
    void exactVersions() {
        assertTrue(matches("1.2.3", "1.2.3"));
        assertTrue(matches("=1.2.3", "1.2.3"));
        assertTrue(matches("v1.2.3", "1.2.3"));
        assertTrue(matches("1.2.3", "1.2.3+build"), "build metadata does not affect matching");
        assertFalse(matches("1.2.3", "1.2.4"));
        assertFalse(matches("1.2.3", "1.2.3-beta"), "a release range rejects prereleases");
    }

    @Test
    void caretKeepsTheLeftmostNonZeroPart() {
        assertTrue(matches("^1.2.3", "1.2.3"));
        assertTrue(matches("^1.2.3", "1.9.9"));
        assertFalse(matches("^1.2.3", "1.2.2"));
        assertFalse(matches("^1.2.3", "2.0.0"));

        assertTrue(matches("^0.2.3", "0.2.5"));
        assertFalse(matches("^0.2.3", "0.3.0"));
        assertFalse(matches("^0.2.3", "0.2.2"));

        assertTrue(matches("^0.0.3", "0.0.3"));
        assertFalse(matches("^0.0.3", "0.0.4"));

        assertTrue(matches("^1.2.x", "1.9.0"));
        assertFalse(matches("^1.2.x", "2.0.0"));
        assertTrue(matches("^0.0.x", "0.0.9"));
        assertFalse(matches("^0.0.x", "0.1.0"));
        assertTrue(matches("^0.0", "0.0.9"));
        assertFalse(matches("^0.0", "0.1.0"));
        assertTrue(matches("^0.x", "0.9.0"));
        assertFalse(matches("^0.x", "1.0.0"));
        assertTrue(matches("^1.x", "1.5.0"));
        assertFalse(matches("^1.x", "2.0.0"));
    }

    @Test
    void tildeAllowsPatchChanges() {
        assertTrue(matches("~1.2.3", "1.2.3"));
        assertTrue(matches("~1.2.3", "1.2.9"));
        assertFalse(matches("~1.2.3", "1.3.0"));

        assertTrue(matches("~1.2", "1.2.0"));
        assertTrue(matches("~1.2", "1.2.9"));
        assertFalse(matches("~1.2", "1.3.0"));

        assertTrue(matches("~1", "1.0.0"));
        assertTrue(matches("~1", "1.9.9"));
        assertFalse(matches("~1", "2.0.0"));
    }

    @Test
    void xRanges() {
        assertTrue(matches("1.x", "1.0.0"));
        assertTrue(matches("1.x", "1.9.9"));
        assertFalse(matches("1.x", "2.0.0"));
        assertTrue(matches("1.2.x", "1.2.9"));
        assertFalse(matches("1.2.x", "1.3.0"));
        assertTrue(matches("1", "1.5.0"));
        assertTrue(matches("1.2", "1.2.5"));
        assertFalse(matches("1.2", "1.3.0"));
        assertTrue(matches("*", "5.0.0"));
        assertTrue(matches("x", "0.0.1"));
        assertTrue(matches("", "1.0.0"));
    }

    @Test
    void comparators() {
        assertFalse(matches(">1.2.3", "1.2.3"));
        assertTrue(matches(">1.2.3", "1.2.4"));
        assertTrue(matches(">=1.2.3", "1.2.3"));
        assertFalse(matches("<2.0.0", "2.0.0"));
        assertTrue(matches("<2.0.0", "1.9.9"));
        assertTrue(matches("<=1.2.3", "1.2.3"));
        assertFalse(matches("<=1.2.3", "1.2.4"));
    }

    @Test
    void aPartialComparatorStepsToTheNextVersion() {
        // >1.2 is >=1.3.0 and >1 is >=2.0.0: a partial does not fill with zeros.
        assertFalse(matches(">1.2", "1.2.9"));
        assertTrue(matches(">1.2", "1.3.0"));
        assertFalse(matches(">1", "1.9.9"));
        assertTrue(matches(">1", "2.0.0"));
        assertTrue(matches(">=1.2", "1.2.0"));
        assertFalse(matches("<=1.2", "1.3.0"));
        assertTrue(matches("<=1.2", "1.2.9"));
        assertFalse(matches("<=1", "2.0.0"));
        assertTrue(matches("<1.2", "1.1.9"));
        assertFalse(matches("<1.2", "1.2.0"));
    }

    @Test
    void hyphenRangesAreInclusiveAndWidenPartialEnds() {
        assertTrue(matches("1.2.3 - 2.3.4", "1.2.3"));
        assertTrue(matches("1.2.3 - 2.3.4", "2.3.4"));
        assertTrue(matches("1.2.3 - 2.3.4", "1.5.0"));
        assertFalse(matches("1.2.3 - 2.3.4", "1.2.2"));
        assertFalse(matches("1.2.3 - 2.3.4", "2.3.5"));

        assertTrue(matches("1.2 - 2.3.4", "1.2.0"));
        assertTrue(matches("1.2.3 - 2.3", "2.3.9"));
        assertFalse(matches("1.2.3 - 2.3", "2.4.0"));
        assertTrue(matches("1.2.3 - 2", "2.9.9"));
        assertFalse(matches("1.2.3 - 2", "3.0.0"));
    }

    @Test
    void spaceIsAndDoublePipeIsOr() {
        assertTrue(matches(">=1.2.7 <1.3.0", "1.2.9"));
        assertFalse(matches(">=1.2.7 <1.3.0", "1.2.6"));
        assertFalse(matches(">=1.2.7 <1.3.0", "1.3.0"));

        assertTrue(matches("^1.0.0 || ^2.0.0", "1.5.0"));
        assertTrue(matches("^1.0.0 || ^2.0.0", "2.5.0"));
        assertFalse(matches("^1.0.0 || ^2.0.0", "3.0.0"));
        assertFalse(matches("^1.0.0 || ^2.0.0", "0.9.0"));
    }

    @Test
    void prereleasesNeedAComparatorOnTheSameCore() {
        assertFalse(matches("^1.0.0", "1.5.0-beta.1"));
        assertFalse(matches("*", "1.2.3-beta"));
        assertFalse(matches(">=1.2.3", "1.2.4-rc.1"));
        assertTrue(matches("^1.0.0-alpha", "1.0.0-beta"));
        assertTrue(matches("^1.0.0-alpha", "1.0.0-alpha.1"));
        // The rule only restricts prerelease versions: releases in the range pass.
        assertTrue(matches("^1.0.0-alpha", "1.0.0"));
        assertTrue(matches("^1.0.0-alpha", "1.5.0"));
        assertFalse(matches("^1.0.0-alpha", "1.5.0-beta"), "another core's prerelease stays out");
        assertFalse(matches("1.2.3", "1.2.3-beta"), "an exact release rejects its prereleases");
        assertTrue(matches("~1.2.3-beta.2", "1.2.3-beta.4"));
        assertFalse(matches("~1.2.3-beta.2", "1.2.3-beta.1"));
        assertTrue(matches("~1.2.3-beta.2", "1.2.3"));
    }

    @Test
    void comparatorsOnAPrereleaseKeepItAsTheBound() {
        // >1.2.3-alpha is not desugared: everything above the prerelease passes.
        assertTrue(matches(">1.2.3-alpha", "1.2.3-beta"));
        assertTrue(matches(">1.2.3-alpha", "1.2.3"));
        assertFalse(matches(">1.2.3-alpha", "1.2.4-alpha"));
        assertFalse(matches(">1.2.3-alpha", "1.2.3-alpha"));

        assertFalse(matches("<1.2.3-alpha", "1.2.3-beta"));
        assertTrue(matches("<1.2.3-alpha", "1.2.2"));
        assertFalse(matches("<1.2.3-alpha", "1.2.3-alpha"));
    }

    @Test
    void referenceVectorsFromNodeSemver() {
        assertTrue(matches("<=0.7.x", "0.7.9"));
        assertFalse(matches("<=0.7.x", "0.8.0"));
        assertFalse(matches(">0.7.x", "0.7.9"));
        assertTrue(matches(">0.7.x", "0.8.0"));
        assertTrue(matches("~>1.2.3", "1.2.9"));
        assertFalse(matches("~>1.2.3", "1.3.0"));
        assertTrue(matches("^0.0", "0.0.0"));
        assertTrue(matches("^0.1.3", "0.1.9"));
        assertFalse(matches("^0.1.3", "0.2.0"));
        assertTrue(matches("^1.1", "1.9.0"));
        assertFalse(matches("^1.1", "2.0.0"));

        // A disjunction binds looser than a hyphen range, exactly as in npm.
        assertTrue(matches("1.x || >=2.5.0 || 5.0.0 - 7.2.3", "1.5.0"));
        assertTrue(matches("1.x || >=2.5.0 || 5.0.0 - 7.2.3", "2.6.0"));
        assertTrue(matches("1.x || >=2.5.0 || 5.0.0 - 7.2.3", "6.0.0"));
        assertTrue(matches("1.x || >=2.5.0 || 5.0.0 - 7.2.3", "8.0.0"));

        assertTrue(matches(">=1.2.3 <1.3.0 || ^2.0.0", "1.2.9"));
        assertTrue(matches(">=1.2.3 <1.3.0 || ^2.0.0", "2.5.0"));
        assertFalse(matches(">=1.2.3 <1.3.0 || ^2.0.0", "1.4.0"));
    }

    @Test
    void anEmptySideOfADisjunctionMeansAny() {
        // As in node-semver: "^1.0.0 ||" and "|| ^1.0.0" are valid, and the
        // empty side matches everything.
        assertTrue(matches("1.2.3 ||", "9.9.9"));
        assertTrue(matches("|| ^1.0.0", "0.0.1"));
        assertTrue(matches("", "1.0.0"));
    }

    @Test
    void toleratesSpacesAfterOperators() {
        assertTrue(matches(">= 1.2.0 < 2.0.0", "1.5.0"));
        assertFalse(matches(">= 1.2.0 < 2.0.0", "2.0.0"));
    }

    @Test
    void rejectsRangesThatDoNotParse() {
        for (String bad : new String[]{"abc", ">=1.2.3.4", "^", ">", "1.2.3 -", "- 1.2.3",
                "1.2.3 - 2.0.0 - 3.0.0", ">=1.0.0 <abc", "not-a-range", "1.2.3 -< 2",
                "1.2.3.4", "latest", ">=1.2.3 || abc"}) {
            assertThrows(IllegalArgumentException.class, () -> SemverRange.parse(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> SemverRange.parse(null));
        assertTrue(SemverRange.tryParse("^1.0.0").isPresent());
        assertTrue(SemverRange.tryParse("nope").isEmpty());
    }

    @Test
    void theErrorNamesTheSubject() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> SemverRange.parse("abc", "'x': 'abc'"));

        assertTrue(error.getMessage().startsWith("'x': 'abc' is not a valid range"), error.getMessage());
    }
}
