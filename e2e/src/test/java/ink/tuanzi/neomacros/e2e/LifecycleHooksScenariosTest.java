package ink.tuanzi.neomacros.e2e;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;
import ink.tuanzi.neomacros.core.module.legacy.LegacyMigrator;
import ink.tuanzi.neomacros.e2e.harness.E2ERuntime;
import ink.tuanzi.neomacros.e2e.harness.ScriptFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lifecycle hooks on the real engine: the session hooks reach only the
 * packages that stay loaded across the switch (a {@code world} package
 * hears its onLoad/onUnload instead), the leave hook fires before the world
 * phase unloads, and a package migrated by the {@link LegacyMigrator} runs
 * on its original semantics.
 */
class LifecycleHooksScenariosTest {

    @TempDir
    Path dir;

    /** The chat output as one string, in firing order. */
    private static String output(E2ERuntime e2e) {
        return e2e.adapter().chatPort().output().stream()
                .collect(Collectors.joining("\n"));
    }

    @Test
    void sessionHooksReachOnlyThePackagesThatStayLoaded() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            ScriptFixtures.write(dir.resolve("scripts"), "sess_always.js", String.join("\n",
                    "export function onWorldJoin() { neo.chat.log('WJ-always'); }",
                    "export function onWorldLeave() { neo.chat.log('WL-always'); }",
                    "export function onUnload() { neo.chat.log('UL-always'); }",
                    ""), "\"lifecycle\": \"always\"");
            ScriptFixtures.write(dir.resolve("scripts"), "sess_world.js", String.join("\n",
                    "export function onLoad() { neo.chat.log('L-world'); }",
                    "export function onWorldJoin() { neo.chat.log('WJ-world'); }",
                    "export function onWorldLeave() { neo.chat.log('WL-world'); }",
                    "export function onUnload() { neo.chat.log('UL-world'); }",
                    ""));
            // The always phase loads with the game; the world package waits.
            e2e.loadPhase(ScriptMeta.Lifecycle.ALWAYS);
            e2e.awaitSettle();

            // A world joins: the staying package hears onWorldJoin first; the
            // world package then loads and hears only onLoad (B32).
            e2e.adapter().lifecyclePort().fireWorldJoin();
            e2e.awaitSettle();
            String out = output(e2e);
            assertTrue(out.contains("WJ-always"), out);
            assertTrue(out.contains("L-world"), out);
            assertFalse(out.contains("WJ-world"), out);
            assertFalse(out.contains("WL-always"), out);

            // The world leaves: onWorldLeave reaches the staying package and
            // fires before the world phase unloads (its onUnload comes last).
            e2e.adapter().lifecyclePort().fireWorldLeave();
            e2e.awaitSettle();
            out = output(e2e);
            assertTrue(out.contains("WL-always"), out);
            assertFalse(out.contains("WL-world"), out);
            assertTrue(out.contains("UL-world"), out);
            assertTrue(out.indexOf("WL-always") < out.indexOf("UL-world"),
                    "the leave hook must fire before the world package unloads: " + out);

            // Quit unloads everything that is left: the always package's onUnload.
            e2e.adapter().lifecyclePort().fireGameQuit();
            e2e.awaitSettle();
            out = output(e2e);
            assertTrue(out.contains("UL-always"), out);
        }
    }

    @Test
    void aMigratedKeypressPackageWorksOnTheRealEngine() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            Path root = dir.resolve("scripts");
            String pkgId = ScriptFixtures.packageId("migrated_key.js");
            Path folder = root.resolve(pkgId);
            Files.createDirectories(folder);
            Files.writeString(folder.resolve("neomacro.yml"), String.join("\n",
                    "package_id: \"" + pkgId + "\"",
                    "name: \"migrated_key\"",
                    "version: \"2.5.0\"",
                    "author: \"e2e\"",
                    "category: keypress",
                    "config:",
                    "  keypress:",
                    "    on: keypress",
                    "    key_code: key.keyboard.m",
                    ""));
            Files.writeString(folder.resolve("index.js"), String.join("\n",
                    "export function startup(ev) {",
                    "  neo.chat.log('MK-' + ev.key + '-' + ev.event);",
                    "}",
                    ""));

            // Migrate through the same pure function the endpoints call,
            // write the result, and drop the old manifest.
            var legacy = LegacyManifestParser.read(folder);
            var plan = LegacyMigrator.plan(legacy, "index.js",
                    Files.readString(folder.resolve("index.js")), name -> null, Map.of());
            assertTrue(plan.applicable(), String.join("; ", plan.notes()));
            Files.writeString(folder.resolve("neomacro.json"), plan.manifestAfter());
            Files.writeString(folder.resolve("index.js"), plan.entryAfter());
            Files.deleteIfExists(folder.resolve("neomacro.yml"));

            // It loads like any current package, and the migrated bindKey
            // fires the old startup body with the old payload shape.
            e2e.loadScript(folder.resolve("index.js"));
            e2e.awaitSettle();
            e2e.adapter().inputPort().fireBinding(
                    "neomacros.key." + pkgId + ".main", "keypress");
            e2e.awaitSettle();
            String out = output(e2e);
            assertTrue(out.contains("MK-key.keyboard.m-keypress"), out);
        }
    }

    @Test
    void aMigratedServicePackageRunsItsStartupOnLoad() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            Path root = dir.resolve("scripts");
            String pkgId = ScriptFixtures.packageId("migrated_service.js");
            Path folder = root.resolve(pkgId);
            Files.createDirectories(folder);
            Files.writeString(folder.resolve("neomacro.yml"), String.join("\n",
                    "package_id: \"" + pkgId + "\"",
                    "name: \"migrated_service\"",
                    "version: \"1.0.0\"",
                    "author: \"e2e\"",
                    "category: services",
                    ""));
            Files.writeString(folder.resolve("index.js"), String.join("\n",
                    "export function startup() { neo.chat.log('MS-started'); }",
                    "export function dispose() { neo.chat.log('MS-stopped'); }",
                    ""));

            var legacy = LegacyManifestParser.read(folder);
            var plan = LegacyMigrator.plan(legacy, "index.js",
                    Files.readString(folder.resolve("index.js")), name -> null, Map.of());
            assertTrue(plan.applicable(), String.join("; ", plan.notes()));
            Files.writeString(folder.resolve("neomacro.json"), plan.manifestAfter());
            Files.writeString(folder.resolve("index.js"), plan.entryAfter());
            Files.deleteIfExists(folder.resolve("neomacro.yml"));

            // Loading is the old activation: startup runs as onLoad.
            e2e.loadScript(folder.resolve("index.js"));
            e2e.awaitSettle();
            String out = output(e2e);
            assertTrue(out.contains("MS-started"), out);
            assertFalse(out.contains("MS-stopped"), out);

            // Unloading is the old dispose.
            e2e.modules().unload(pkgId);
            e2e.awaitSettle();
            assertTrue(output(e2e).contains("MS-stopped"), output(e2e));
        }
    }
}
