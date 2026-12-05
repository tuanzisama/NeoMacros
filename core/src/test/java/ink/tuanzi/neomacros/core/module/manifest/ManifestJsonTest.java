package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The written form of {@code neomacro.json}: 2-space indent and the fixed key order (B35). */
class ManifestJsonTest {

    @Test
    void writesEveryFieldInOrderWithTwoSpaceIndent() {
        MacroManifest manifest = new MacroManifest(
                "tuanzi.coord_hud", "coord_hud", "1.2.0", "tuanzi",
                "坐标 HUD，按 J 开关", "MIT", "", "", "index.js",
                Map.of(".", "./index.js"), ScriptMeta.Lifecycle.WORLD,
                Map.of("tuanzi.sample_lib", MacroManifest.Dependency.of("^1.2.0")), Map.of(),
                new MacroManifest.Engines(">=0.9.0", List.of("26.*")), List.of(), List.of("hud", "coords"));

        assertEquals("""
                {
                  "package_id": "tuanzi.coord_hud",
                  "name": "coord_hud",
                  "version": "1.2.0",
                  "author": "tuanzi",
                  "description": "坐标 HUD，按 J 开关",
                  "license": "MIT",
                  "main": "index.js",
                  "exports": {
                    ".": "./index.js"
                  },
                  "lifecycle": "world",
                  "dependencies": {
                    "tuanzi.sample_lib": "^1.2.0"
                  },
                  "engines": {
                    "neomacros": ">=0.9.0",
                    "minecraft": "26.*"
                  },
                  "keywords": [
                    "hud",
                    "coords"
                  ]
                }
                """, manifest.toJson());
    }

    @Test
    void leavesEmptyOptionalFieldsOutButAlwaysSpellsTheLifecycle() {
        MacroManifest manifest = new MacroManifest(
                "someone.price_api", "price_api", "1.0.0", "someone",
                "", "", "", "", "",
                Map.of(), ScriptMeta.Lifecycle.ALWAYS,
                Map.of(), Map.of(), MacroManifest.Engines.EMPTY, List.of(), List.of());

        assertEquals("""
                {
                  "package_id": "someone.price_api",
                  "name": "price_api",
                  "version": "1.0.0",
                  "author": "someone",
                  "lifecycle": "always"
                }
                """, manifest.toJson());
    }

    @Test
    void aDependencyWithASourceTakesTheLongForm() {
        MacroManifest manifest = new MacroManifest(
                "a.b", "b", "1.0.0", "a", "", "", "", "", "",
                Map.of(), null,
                Map.of("x.y", new MacroManifest.Dependency(">=1.0.0 <2.0.0", "https://market.example/index.json")),
                Map.of("p.q", MacroManifest.Dependency.of("~2.1")),
                new MacroManifest.Engines("", List.of("26.1", "26.2")), List.of("net"), List.of());

        assertEquals("""
                {
                  "package_id": "a.b",
                  "name": "b",
                  "version": "1.0.0",
                  "author": "a",
                  "lifecycle": "world",
                  "dependencies": {
                    "x.y": {
                      "version": ">=1.0.0 <2.0.0",
                      "url": "https://market.example/index.json"
                    }
                  },
                  "services": {
                    "p.q": "~2.1"
                  },
                  "engines": {
                    "minecraft": [
                      "26.1",
                      "26.2"
                    ]
                  },
                  "permissions": [
                    "net"
                  ]
                }
                """, manifest.toJson());
    }

    @Test
    void writtenTextParsesBackToTheSameManifest() {
        MacroManifest original = new MacroManifest(
                "tuanzi.coord_hud", "coord_hud", "1.2.0", "tuanzi",
                "坐标 HUD", "MIT", "https://neomacros.tuanzi.ink", "", "src/main.js",
                exportsInOrder(".", "./src/main.js", "./text", "./src/text.js"),
                ScriptMeta.Lifecycle.MANUAL,
                Map.of("tuanzi.sample_lib", MacroManifest.Dependency.of("^1.2.0")),
                Map.of("someone.price_api", MacroManifest.Dependency.of("^1.0.0")),
                new MacroManifest.Engines(">=0.9.0", List.of("26.*")), List.of("fs", "net"), List.of("hud"));

        MacroManifest parsed = ManifestParser.parseText(original.toJson(), "neomacro.json", m -> { });

        assertEquals(original, parsed);
        assertEquals(original.toJson(), parsed.toJson());
    }

    /** An exports map in the order given: Map.of does not keep one. */
    private static Map<String, String> exportsInOrder(String... pairs) {
        Map<String, String> exports = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            exports.put(pairs[i], pairs[i + 1]);
        }
        return exports;
    }

    @Test
    void theWrittenTextIsStrictJson() {
        MacroManifest manifest = new MacroManifest(
                "a.b", "b", "1.0.0", "a", "", "", "", "", "",
                Map.of(), ScriptMeta.Lifecycle.WORLD, Map.of(), Map.of(),
                MacroManifest.Engines.EMPTY, List.of(), List.of("x"));

        Map<String, Object> document = ManifestParser.readDocument(manifest.toJson(), "neomacro.json");

        assertEquals(List.of("package_id", "name", "version", "author", "lifecycle", "keywords"),
                List.copyOf(document.keySet()));
        assertNull(document.get("main"));
    }
}
