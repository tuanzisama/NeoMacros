package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Locates and parses the {@code neomacro.json} declaration of one package
 * folder. The file name is the whole contract: only strict JSON under that
 * exact name is a manifest. A {@code neomacro.yml} beside it (or instead
 * of it) marks a package that predates 0.9 and is read by
 * {@link LegacyManifestParser}, never by this class.
 */
public final class ManifestParser {

    /** The one manifest file name a 0.9 package uses. */
    public static final String FILE_NAME = "neomacro.json";

    /** The pre-0.9 YAML manifest; its presence alone marks a package as needing migration. */
    public static final String LEGACY_FILE_NAME = "neomacro.yml";

    private ManifestParser() {
    }

    /**
     * Parses a manifest directly from text (in-memory package inspection
     * before anything touches disk). {@code fileName} names the file in
     * error messages.
     */
    public static MacroManifest parseText(String text, String fileName, Consumer<String> warn) {
        if (fileName == null || !fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".json")) {
            throw new ManifestParseException(fileName + ": unsupported manifest format"
                    + " (packages use a strict JSON " + FILE_NAME + ")");
        }
        Map<String, Object> document = readDocument(text, fileName);
        if (LegacyManifestParser.hasLegacyFields(document)) {
            throw new ManifestParseException(fileName + " declares pre-0.9 fields"
                    + " (config, category, key, events, on, modifiers, autostart); the package needs migration");
        }
        return MacroManifest.from(document, fileName, warn);
    }

    /**
     * Reads one manifest text as a strict JSON object; every syntax
     * violation carries its line and column.
     */
    public static Map<String, Object> readDocument(String text, String fileName) {
        return StrictJson.parseObject(text, fileName);
    }
}
