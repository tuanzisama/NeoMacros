package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code neomacro.json}: field validation (§3.3–§3.4) and the pre-0.9 markers. */
class ManifestParserTest {

    /** The four required fields of {@code tuanzi.demo}. */
    private static final String IDENTITY = """
            "package_id": "tuanzi.demo", "name": "demo", "version": "1.2.0", "author": "tuanzi"
            """;

    /** Builds a manifest object from field lines. */
    private static String json(String... fields) {
        return "{\n" + String.join(",\n", fields) + "\n}\n";
    }

    private static MacroManifest parse(String text) {
        return ManifestParser.parseText(text, "neomacro.json", m -> { });
    }

    private static ManifestParseException rejection(String text) {
        return assertThrows(ManifestParseException.class, () -> parse(text));
    }

    @Test
    void parsesEveryField() {
        MacroManifest manifest = parse(json(
                IDENTITY,
                "\"description\": \"坐标 HUD，按 J 开关\"",
                "\"license\": \"MIT\"",
                "\"homepage\": \"https://neomacros.tuanzi.ink\"",
                "\"supportURL\": \"https://github.com/tuanzisama/NeoMacros/issues\"",
                "\"main\": \"index.js\"",
                "\"exports\": { \".\": \"./index.js\", \"./text\": \"./src/text.js\" }",
                "\"lifecycle\": \"world\"",
                "\"dependencies\": { \"tuanzi.sample_lib\": \"^1.2.0\" }",
                "\"services\": { \"someone.price_api\": \"^1.0.0\" }",
                "\"engines\": { \"neomacros\": \">=0.9.0\", \"minecraft\": \"26.*\" }",
                "\"permissions\": []",
                "\"keywords\": [\"hud\", \"coords\"]"));

        assertEquals("tuanzi.demo", manifest.packageId());
        assertEquals("demo", manifest.name());
        assertEquals("1.2.0", manifest.version());
        assertEquals("tuanzi", manifest.author());
        assertEquals("坐标 HUD，按 J 开关", manifest.description());
        assertEquals("MIT", manifest.license());
        assertEquals("https://neomacros.tuanzi.ink", manifest.homepage());
        assertEquals("https://github.com/tuanzisama/NeoMacros/issues", manifest.supportURL());
        assertEquals("index.js", manifest.main());
        assertEquals(Map.of(".", "./index.js", "./text", "./src/text.js"), manifest.exports());
        assertEquals(ScriptMeta.Lifecycle.WORLD, manifest.lifecycle());
        assertEquals(Map.of("tuanzi.sample_lib", MacroManifest.Dependency.of("^1.2.0")),
                manifest.dependencies());
        assertEquals(Map.of("someone.price_api", MacroManifest.Dependency.of("^1.0.0")),
                manifest.services());
        assertEquals(">=0.9.0", manifest.engines().neomacros());
        assertEquals(List.of("26.*"), manifest.engines().minecraft());
        assertEquals(List.of(), manifest.permissions());
        assertEquals(List.of("hud", "coords"), manifest.keywords());
    }

    @Test
    void optionalFieldsDefault() {
        MacroManifest manifest = parse(json(IDENTITY));

        assertEquals("", manifest.description());
        assertEquals("", manifest.license());
        assertEquals("", manifest.homepage());
        assertEquals("", manifest.supportURL());
        assertEquals("", manifest.main());
        assertEquals(Map.of(), manifest.exportsOrEmpty());
        assertEquals(ScriptMeta.Lifecycle.WORLD, manifest.lifecycleOrDefault());
        assertEquals(Map.of(), manifest.dependencies());
        assertEquals(Map.of(), manifest.services());
        assertEquals(MacroManifest.Engines.EMPTY, manifest.enginesOrEmpty());
        assertEquals(List.of(), manifest.permissions());
        assertEquals(List.of(), manifest.keywords());
    }

    @Test
    void lifecycleAcceptsTheThreeTokensInAnyCase() {
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, parse(json(IDENTITY, "\"lifecycle\": \"always\"")).lifecycle());
        assertEquals(ScriptMeta.Lifecycle.WORLD, parse(json(IDENTITY, "\"lifecycle\": \"World\"")).lifecycle());
        assertEquals(ScriptMeta.Lifecycle.MANUAL, parse(json(IDENTITY, "\"lifecycle\": \" MANUAL \"")).lifecycle());
    }

    @Test
    void lifecycleMustBeOneOfThreeValues() {
        ManifestParseException token = rejection(json(IDENTITY, "\"lifecycle\": \"foo\""));
        assertEquals("neomacro.json: lifecycle 'foo' must be one of always, world, manual", token.getMessage());

        ManifestParseException type = rejection(json(IDENTITY, "\"lifecycle\": true"));
        assertTrue(type.getMessage().contains("field 'lifecycle' must be a JSON string"), type.getMessage());
    }

    @Test
    void requiredFieldsAreEnforced() {
        ManifestParseException e = rejection(json("\"description\": \"nothing else\""));
        assertTrue(e.getMessage().contains("'package_id'"), e.getMessage());
        assertTrue(e.getMessage().contains("'name'"), e.getMessage());
        assertTrue(e.getMessage().contains("'version'"), e.getMessage());
        assertTrue(e.getMessage().contains("'author'"), e.getMessage());
    }

    @Test
    void scalarsMustBeJsonStrings() {
        ManifestParseException number = rejection(json(
                "\"package_id\": \"a.b\", \"name\": \"b\", \"version\": 1.2, \"author\": \"a\""));
        assertTrue(number.getMessage().contains("field 'version' must be a JSON string (quote the value)"),
                number.getMessage());

        ManifestParseException empty = rejection(json(
                "\"package_id\": \"a.b\", \"name\": \"b\", \"version\": \" \", \"author\": \"a\""));
        assertTrue(empty.getMessage().contains("field 'version' must not be empty"), empty.getMessage());

        ManifestParseException optional = rejection(json(IDENTITY, "\"description\": 42"));
        assertTrue(optional.getMessage().contains("field 'description' must be a JSON string"),
                optional.getMessage());
    }

    @Test
    void authorNameAndPackageIdEnforceSlugGrammarAndConsistency() {
        // Uppercase / hyphen rejected in name and author
        assertTrue(rejection(json("\"package_id\": \"a.bad-name\", \"name\": \"bad-name\","
                + " \"version\": \"1.0.0\", \"author\": \"a\"")).getMessage().contains("'name'"));
        assertTrue(rejection(json("\"package_id\": \"Alice.demo\", \"name\": \"demo\","
                + " \"version\": \"1.0.0\", \"author\": \"Alice\"")).getMessage().contains("'author'"));

        // Digits and underscores are allowed
        assertEquals("user_01.fish4gold", parse(json(
                "\"package_id\": \"user_01.fish4gold\", \"name\": \"fish4gold\","
                        + " \"version\": \"1.0.0\", \"author\": \"user_01\"")).packageId());

        // package_id must be <author>.<name>
        ManifestParseException mismatch = rejection(json(
                "\"package_id\": \"other.demo\", \"name\": \"demo\", \"version\": \"1.0.0\", \"author\": \"alice\""));
        assertTrue(mismatch.getMessage().contains("'alice.demo'"), mismatch.getMessage());

        // Three segments do not form a package id.
        ManifestParseException dots = rejection(json(
                "\"package_id\": \"a.b.c\", \"name\": \"b\", \"version\": \"1.0.0\", \"author\": \"a\""));
        assertTrue(dots.getMessage().contains("must match '<author>.<name>'"), dots.getMessage());
    }

    @Test
    void unknownFieldsWarnButDoNotReject() {
        List<String> warnings = new ArrayList<>();
        MacroManifest manifest = ManifestParser.parseText(json(IDENTITY, "\"typoField\": \"oops\""),
                "neomacro.json", warnings::add);

        assertEquals("demo", manifest.name());
        assertEquals(List.of("neomacro.json: unknown field 'typoField' ignored"), warnings);
    }

    @Test
    void dependenciesAcceptTheShortAndTheLongForm() {
        MacroManifest manifest = parse(json(IDENTITY,
                "\"dependencies\": {"
                        + "\"tuanzi.sample_lib\": \"^1.2.0\","
                        + "\"other.thing\": { \"version\": \">=1.0.0 <2.0.0\","
                        + " \"url\": \"https://market.example/index.json\" },"
                        + "\"someone.price_api\": \"*\" }",
                "\"services\": { \"someone.price_api\": \"^1.0.0\" }"));

        assertEquals(MacroManifest.Dependency.of("^1.2.0"),
                manifest.dependencies().get("tuanzi.sample_lib"));
        assertEquals(new MacroManifest.Dependency(">=1.0.0 <2.0.0", "https://market.example/index.json"),
                manifest.dependencies().get("other.thing"));
        // The same package may be imported and called as a service.
        assertTrue(manifest.dependencies().containsKey("someone.price_api"));
        assertTrue(manifest.services().containsKey("someone.price_api"));
    }

    @Test
    void dependenciesMustBeAnObject() {
        assertEquals("neomacro.json: 'dependencies' must be an object mapping package id to version range",
                rejection(json(IDENTITY, "\"dependencies\": [\"a.b\"]")).getMessage());
        assertEquals("neomacro.json: 'services' must be an object mapping package id to version range",
                rejection(json(IDENTITY, "\"services\": \"^1.0.0\"")).getMessage());
    }

    @Test
    void dependencyKeysMustBePackageIdsAndNotThePackageItself() {
        assertEquals("neomacro.json: dependencies key 'sample_lib' must be a <author>.<name> package id",
                rejection(json(IDENTITY, "\"dependencies\": { \"sample_lib\": \"^1.0.0\" }")).getMessage());
        assertEquals("neomacro.json: dependencies must not reference the package itself ('tuanzi.demo')",
                rejection(json(IDENTITY, "\"dependencies\": { \"tuanzi.demo\": \"^1.0.0\" }")).getMessage());
        assertEquals("neomacro.json: services must not reference the package itself ('tuanzi.demo')",
                rejection(json(IDENTITY, "\"services\": { \"tuanzi.demo\": \"^1.0.0\" }")).getMessage());
    }

    @Test
    void dependencyRangesMustParse() {
        assertEquals("neomacro.json: 'a.b': 'abc' is not a valid range (npm semver: ^1.2.0, ~1.2,"
                        + " >=1.0.0 <2.0.0, 1.x, *)",
                rejection(json(IDENTITY, "\"dependencies\": { \"a.b\": \"abc\" }")).getMessage());
        assertEquals("neomacro.json: 'a.b'.version must be a version range string",
                rejection(json(IDENTITY, "\"dependencies\": { \"a.b\": { \"version\": 1 } }")).getMessage());
        assertEquals("neomacro.json: 'a.b' in 'dependencies' must be a version range string or {version, url}",
                rejection(json(IDENTITY, "\"dependencies\": { \"a.b\": [\"1\"] }")).getMessage());
    }

    @Test
    void dependencyUrlMustBeHttp() {
        assertEquals("neomacro.json: 'a.b'.url must be an http(s) marketplace index URL",
                rejection(json(IDENTITY,
                        "\"dependencies\": { \"a.b\": { \"version\": \"^1.0.0\", \"url\": \"ftp://x\" } }"))
                        .getMessage());
        assertEquals("neomacro.json: 'a.b'.url must be an http(s) marketplace index URL",
                rejection(json(IDENTITY,
                        "\"dependencies\": { \"a.b\": { \"version\": \"^1.0.0\", \"url\": 7 } }"))
                        .getMessage());
    }

    @Test
    void exportsPathsMustStayInsideThePackage() {
        assertEquals("neomacro.json: exports['./x'] escapes the package folder",
                rejection(json(IDENTITY, "\"exports\": { \"./x\": \"../secret.js\" }")).getMessage());
        assertEquals("neomacro.json: exports['./x'] escapes the package folder",
                rejection(json(IDENTITY, "\"exports\": { \"./x\": \"C:/evil.js\" }")).getMessage());
        assertEquals("neomacro.json: exports['./x'] must be a package-relative file path",
                rejection(json(IDENTITY, "\"exports\": { \"./x\": \" \" }")).getMessage());
        // Climbing out and back in stays inside; the declared text is kept verbatim.
        assertEquals("./a/../src/text.js", parse(json(IDENTITY,
                "\"exports\": { \"./x\": \"./a/../src/text.js\" }")).exports().get("./x"));
    }

    @Test
    void enginesValidateBothRanges() {
        MacroManifest.Engines engines = parse(json(IDENTITY,
                "\"engines\": { \"neomacros\": \">=0.9.0\", \"minecraft\": [\"26.1\", \"26.2\"] }"))
                .engines();
        assertEquals(">=0.9.0", engines.neomacros());
        assertEquals(List.of("26.1", "26.2"), engines.minecraft());

        // "0.9" is a valid npm range (0.9.x); four segments are not.
        assertEquals("0.9", parse(json(IDENTITY, "\"engines\": { \"neomacros\": \"0.9\" }"))
                .engines().neomacros());
        assertEquals("neomacro.json: engines.neomacros '0.9.0.1' is not a valid range (npm semver: ^1.2.0,"
                        + " ~1.2, >=1.0.0 <2.0.0, 1.x, *)",
                rejection(json(IDENTITY, "\"engines\": { \"neomacros\": \"0.9.0.1\" }")).getMessage());
        assertEquals("neomacro.json: 'engines' must be an object ({neomacros, minecraft})",
                rejection(json(IDENTITY, "\"engines\": \"26.*\"")).getMessage());
        assertEquals("neomacro.json: engines.minecraft must be a version wildcard or a list of them"
                        + " (26.*, [26.1, 26.2])",
                rejection(json(IDENTITY, "\"engines\": { \"minecraft\": 26 }")).getMessage());
        assertEquals("neomacro.json: 'engines.neomacros' must be a version range string",
                rejection(json(IDENTITY, "\"engines\": { \"neomacros\": 1 }")).getMessage());
    }

    @Test
    void stringArraysRejectOtherTypes() {
        assertEquals("neomacro.json: 'permissions' must be an array of strings",
                rejection(json(IDENTITY, "\"permissions\": \"fs\"")).getMessage());
        assertEquals("neomacro.json: 'keywords' must be an array of strings",
                rejection(json(IDENTITY, "\"keywords\": [1]")).getMessage());
        assertEquals(List.of("fs", "net"), parse(json(IDENTITY, "\"permissions\": [\"FS\", \"net \"]"))
                .permissions());
    }

    @Test
    void oldBehaviorFieldsMarkThePackageAsNeedingMigration() {
        for (String legacy : List.of(
                "\"config\": { \"keypress\": { \"key_code\": \"key.keyboard.j\" } }",
                "\"category\": \"keypress\"",
                "\"key\": \"key.keyboard.j\"",
                "\"events\": [\"chat:receive\"]",
                "\"on\": \"keydown\"",
                "\"modifiers\": [\"ctrl\"]",
                "\"autostart\": false")) {
            ManifestParseException e = rejection(json(IDENTITY, legacy));
            assertTrue(e.getMessage().contains("the package needs migration"),
                    "legacy field should mark migration: " + legacy + " -> " + e.getMessage());
        }
    }

    @Test
    void yamlIsNotAManifestFormat() {
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parseText("package_id: a.b\n", "neomacro.yml", m -> { }));
        assertTrue(e.getMessage().contains("unsupported manifest format"), e.getMessage());
    }

    @Test
    void syntaxErrorsCarryTheirPosition() {
        ManifestParseException e = rejection("{\n  \"name\": \"x\"\n  // note\n}\n");
        assertEquals("neomacro.json:3:3: unexpected '/' (comments are not allowed in the manifest)",
                e.getMessage());
    }
}
