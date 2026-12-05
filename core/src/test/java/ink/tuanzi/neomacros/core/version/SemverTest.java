package ink.tuanzi.neomacros.core.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SemverTest {

    @Test
    void parsesCorePrereleaseAndBuild() {
        Semver v = Semver.parse("1.20.3-beta.2+build.7");

        assertEquals(1, v.major());
        assertEquals(20, v.minor());
        assertEquals(3, v.patch());
        assertEquals(java.util.List.of("beta", "2"), v.prerelease());
        assertEquals("build.7", v.build());
        assertEquals("1.20.3-beta.2+build.7", v.toString());
        assertEquals("1.20.3", v.core());
        assertTrue(v.isPrerelease());
    }

    @Test
    void acceptsTheVPrefixAndDropsNothingElse() {
        assertEquals("1.2.3", Semver.parse("v1.2.3").toString());
        assertFalse(Semver.parse("1.2.3").isPrerelease());
        assertEquals("", Semver.parse("1.2.3").build());
    }

    @Test
    void rejectsMalformedVersions() {
        for (String bad : new String[]{"1.2", "1", "01.2.3", "1.2.3.4", "1.2.3-01", "abc",
                "1.2.3-", "", "  ", "1.2.3+", "latest"}) {
            assertThrows(IllegalArgumentException.class, () -> Semver.parse(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> Semver.parse(null));
    }

    @Test
    void ordersByTheSemverSpecification() {
        String[] ascending = {
            "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
            "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0",
            "1.0.1", "1.1.0", "2.0.0", "10.0.0"};
        for (int i = 1; i < ascending.length; i++) {
            Semver lower = Semver.parse(ascending[i - 1]);
            Semver higher = Semver.parse(ascending[i]);
            assertTrue(lower.compareTo(higher) < 0, ascending[i - 1] + " < " + ascending[i]);
            assertTrue(higher.compareTo(lower) > 0, ascending[i] + " > " + ascending[i - 1]);
            assertEquals(0, higher.compareTo(higher));
        }
    }

    @Test
    void buildMetadataIsIgnoredByComparison() {
        assertEquals(0, Semver.parse("1.2.3+build.1").compareTo(Semver.parse("1.2.3+other")));
        assertTrue(Semver.parse("1.2.3+a").sameCore(Semver.parse("1.2.3+b")));
        assertFalse(Semver.parse("1.2.3").sameCore(Semver.parse("1.2.4")));
    }

    @Test
    void withPrereleaseKeepsTheCore() {
        Semver v = Semver.of(0, 2, 3).withPrerelease("beta.2");

        assertEquals("0.2.3-beta.2", v.toString());
        assertEquals("0.2.3", Semver.of(0, 2, 3).withPrerelease("").toString());
    }
}
