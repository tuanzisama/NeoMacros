package ink.tuanzi.neomacros.e2e.harness;

import ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The one identity rule and the one writer behind the e2e scenario fixtures.
 * A fixture named {@code g032-hud-layer.js} is born in the package_id format
 * as {@code e2e.g032_hud_layer} (folder, package_id, and bare name all derive
 * from {@link PackageIdMigrator#slug}), so scenarios address their scripts by
 * {@link #packageId(String)} and never depend on a discovery-time migration.
 * Every {@code *ScenariosTest.fixture(...)} delegates here.
 */
public final class ScriptFixtures {

    /** The author slug of every e2e fixture. */
    public static final String AUTHOR = "e2e";

    private ScriptFixtures() {
    }

    /** The bare name of the fixture written for {@code scriptName} (a {@code .js} suffix is dropped). */
    public static String slug(String scriptName) {
        String stem = scriptName.endsWith(".js")
                ? scriptName.substring(0, scriptName.length() - 3) : scriptName;
        return PackageIdMigrator.slug(stem);
    }

    /** The package id of the fixture written for {@code scriptName}: {@code e2e.<slug>}. */
    public static String packageId(String scriptName) {
        return AUTHOR + "." + slug(scriptName);
    }

    /** The folder of the fixture written for {@code scriptName} under {@code scriptsDir}. */
    public static Path folder(Path scriptsDir, String scriptName) {
        return scriptsDir.resolve(packageId(scriptName));
    }

    /**
     * Writes one package folder: a strict {@code neomacro.json} (identity in
     * package_id format, then any {@code extraManifestFields} — JSON member
     * lines such as {@code "permissions": ["fs"]}) and the entry file. The
     * entry source is used verbatim: a scenario that needs a lifecycle hook
     * exports it itself.
     */
    public static Path write(Path scriptsDir, String scriptName, String source,
                             String... extraManifestFields) throws IOException {
        String slug = slug(scriptName);
        String packageId = AUTHOR + "." + slug;
        Path folder = scriptsDir.resolve(packageId);
        Files.createDirectories(folder);
        StringBuilder manifest = new StringBuilder();
        manifest.append("{\n");
        manifest.append("  \"package_id\": \"").append(packageId).append("\",\n");
        manifest.append("  \"name\": \"").append(slug).append("\",\n");
        manifest.append("  \"version\": \"1.0.0\",\n");
        manifest.append("  \"author\": \"").append(AUTHOR).append("\"");
        for (String field : extraManifestFields) {
            manifest.append(",\n  ").append(field);
        }
        manifest.append("\n}\n");
        Files.writeString(folder.resolve("neomacro.json"), manifest.toString());
        Files.writeString(folder.resolve("index.js"), source + "\n");
        return folder;
    }
}
