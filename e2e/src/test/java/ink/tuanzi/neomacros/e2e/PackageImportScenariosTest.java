package ink.tuanzi.neomacros.e2e;

import ink.tuanzi.neomacros.e2e.harness.E2ERuntime;
import ink.tuanzi.neomacros.e2e.harness.ScriptFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The import channel through the full harness (§14.1 E-3): a plain package
 * imports a dependency by its bare specifier, and a dual-purpose package
 * (activation in onLoad) shares its exports without activating the
 * importer's copy — the imported module stays dormant.
 */
class PackageImportScenariosTest {

    @TempDir
    Path dir;

    /** Polls the chat output until the fragment lands or the deadline passes. */
    private static boolean saw(E2ERuntime e2e, String fragment) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (e2e.adapter().chatPort().output().stream().anyMatch(l -> l.contains(fragment))) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    @Test
    void aPlainPackageImportsItsDependency() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            ScriptFixtures.write(dir.resolve("scripts"), "sample_lib.js", String.join("\n",
                    "export function greet() { return 'hello-from-lib'; }",
                    ""));
            ScriptFixtures.write(dir.resolve("scripts"), "importer.js", String.join("\n",
                    "import { greet } from 'e2e.sample_lib';",
                    "neo.chat.log('IMPORTED-' + greet());",
                    ""), "\"dependencies\": { \"e2e.sample_lib\": \"^1.0.0\" }");
            e2e.loadScript(dir.resolve("scripts").resolve("importer.js"));

            assertTrue(saw(e2e, "IMPORTED-hello-from-lib"),
                    "output: " + e2e.adapter().chatPort().output());
        }
    }

    @Test
    void aDualPurposePackageSharesExportsWithoutActivatingTheImport() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            // The lib activates in onLoad (its own host load); the importing
            // package receives a dormant copy: no onLoad, no registrations.
            ScriptFixtures.write(dir.resolve("scripts"), "active_lib.js", String.join("\n",
                    "let tickHits = 0;",
                    "export function hits() { return tickHits; }",
                    "export function activate() { throw new Error('must not run on import'); }",
                    "export function onLoad() {",
                    "  neo.events.on('tick', () => {",
                    "    tickHits++;",
                    "    if (tickHits === 1) neo.chat.log('LIB-ACTIVATED');",
                    "  });",
                    "}",
                    ""));
            ScriptFixtures.write(dir.resolve("scripts"), "dual_app.js", String.join("\n",
                    "import { hits } from 'e2e.active_lib';",
                    "neo.chat.log('APP-EXPORTS-OK');",
                    ""), "\"dependencies\": { \"e2e.active_lib\": \"*\" }");

            // The host loads the lib itself: its onLoad runs and registers.
            e2e.loadScript(dir.resolve("scripts").resolve("active_lib.js"));
            e2e.loadScript(dir.resolve("scripts").resolve("dual_app.js"));
            assertTrue(saw(e2e, "APP-EXPORTS-OK"),
                    "output: " + e2e.adapter().chatPort().output());

            // One tick, one registration: the lib's own — the importer's copy
            // never activated (its onLoad is not a hook the host calls on import,
            // and the gate ignores its top-level registrations; here it has none).
            e2e.adapter().lifecyclePort().fireTick(1);
            assertTrue(saw(e2e, "LIB-ACTIVATED"), "output: " + e2e.adapter().chatPort().output());
            long activated = e2e.adapter().chatPort().output().stream()
                    .filter(l -> l.contains("LIB-ACTIVATED")).count();
            assertEquals(1L, activated, "output: " + e2e.adapter().chatPort().output());
        }
    }
}
