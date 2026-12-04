package ink.tuanzi.neomacros.core.module.manifest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Flattens the legacy two-level macros layout ({@code
 * macros/<category>/<package_id>/}) into the flat {@code
 * macros/<package_id>/} layout on first discovery: each package folder is
 * moved to the macros root, a missing top-level {@code category} field is
 * injected into its manifest, and emptied category directories are removed.
 *
 * <p>Conflicts (a package folder already present at the root) are skipped
 * with a warning; nothing is ever overwritten or deleted. Safe to call
 * repeatedly: without legacy category directories it is a no-op, so it can
 * run on every discovery pass.
 */
public final class CategoryFolderMigrator {

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static final Pattern TOP_LEVEL_KEY = Pattern.compile("^([A-Za-z0-9_-]+)\\s*:(.*)$");

    private CategoryFolderMigrator() {
    }

    /**
     * Moves every package folder still living under a legacy category
     * directory ({@code keypress}, {@code event}, {@code services}) to the
     * macros root. {@code warn} receives one line per skipped conflict and
     * per completed move.
     */
    public static void flattenIfNeeded(Path macrosRoot, Consumer<String> warn) {
        for (ScriptCategory category : ScriptCategory.values()) {
            Path categoryDir = macrosRoot.resolve(category.dirName());
            if (!Files.isDirectory(categoryDir)) {
                continue;
            }
            flattenCategoryDir(macrosRoot, categoryDir, category, warn);
        }
    }

    /** Whether {@code folderName} is one of the legacy category directory names. */
    public static boolean isLegacyCategoryDir(String folderName) {
        return ScriptCategory.fromDirName(folderName) != null;
    }

    private static void flattenCategoryDir(Path macrosRoot, Path categoryDir,
                                           ScriptCategory category, Consumer<String> warn) {
        List<Path> folders;
        try (Stream<Path> files = Files.list(categoryDir)) {
            folders = files.filter(Files::isDirectory)
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            warn.accept("cannot flatten legacy '" + category.dirName() + "' folder: " + e.getMessage());
            return;
        }
        boolean allMoved = true;
        for (Path folder : folders) {
            String name = folder.getFileName().toString();
            Path target = macrosRoot.resolve(name);
            if (Files.exists(target)) {
                warn.accept("cannot flatten legacy '" + category.dirName() + "/" + name
                        + "': '" + name + "' already exists at the macros root (resolve the"
                        + " duplicate manually; nothing was overwritten)");
                allMoved = false;
                continue;
            }
            try {
                Files.move(folder, target);
            } catch (IOException e) {
                warn.accept("cannot move legacy '" + category.dirName() + "/" + name
                        + "' to the macros root: " + e.getMessage());
                allMoved = false;
                continue;
            }
            injectCategoryField(target, category);
            warn.accept("flattened legacy script folder '" + category.dirName() + "/" + name
                    + "' -> '" + name + "' (category: " + category.dirName() + ")");
        }
        if (allMoved) {
            try {
                Files.delete(categoryDir);
            } catch (IOException e) {
                warn.accept("legacy '" + category.dirName() + "' folder is empty but could"
                        + " not be removed: " + e.getMessage());
            }
        } else if (!folders.isEmpty()) {
            warn.accept("legacy '" + category.dirName() + "' folder kept: it still contains"
                    + " unresolved scripts");
        }
    }

    /**
     * Adds a top-level {@code category: <token>} to the moved folder's
     * primary manifest when it does not declare one yet; manifest syntax
     * errors are left to {@link ManifestParser} with full diagnostics.
     */
    private static void injectCategoryField(Path folder, ScriptCategory category) {
        Path manifestFile = PackageIdMigrator.locatePrimaryManifest(folder);
        if (manifestFile == null) {
            return;
        }
        String fileName = manifestFile.getFileName().toString();
        String originalText;
        try {
            originalText = Files.readString(manifestFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        String rewritten = ensureManifestCategory(originalText, fileName, category);
        if (rewritten == originalText) {
            return;
        }
        try {
            Files.writeString(manifestFile, rewritten, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // The folder still loads: parse falls back to config-based inference.
        }
    }

    /**
     * Returns {@code manifestText} with a top-level {@code category} field
     * added for {@code category} when it does not declare one (or is
     * unparseable — those errors surface at parse time); the input text is
     * returned unchanged otherwise.
     */
    public static String ensureManifestCategory(String manifestText, String fileName,
                                                ScriptCategory category) {
        Map<String, Object> doc = PackageIdMigrator.parseRawDocument(manifestText, fileName);
        if (doc == null || doc.get("category") != null) {
            return manifestText;
        }
        return fileName.endsWith(".json")
                ? ensureJsonCategory(manifestText, category.dirName())
                : ensureYamlCategory(manifestText, category.dirName());
    }

    /**
     * Inserts a top-level {@code category} after the identity keys in a YAML
     * manifest while preserving comments, blank lines, and all other
     * keys/sections.
     */
    private static String ensureYamlCategory(String yamlText, String token) {
        String eol = yamlText.contains("\r\n") ? "\r\n" : "\n";
        boolean trailingNewline = yamlText.endsWith("\n") || yamlText.endsWith("\r");
        String[] rawLines = yamlText.split("\r?\n", -1);
        int limit = trailingNewline && rawLines.length > 0 && rawLines[rawLines.length - 1].isEmpty()
                ? rawLines.length - 1 : rawLines.length;

        List<String> lines = new ArrayList<>(limit + 1);
        int insertAfter = -1;
        boolean replaced = false;
        for (int i = 0; i < limit; i++) {
            String line = rawLines[i];
            Matcher m = TOP_LEVEL_KEY.matcher(line);
            if (!replaced && m.matches() && "category".equals(m.group(1))) {
                lines.add("category: " + PackageIdMigrator.yamlQuote(token)
                        + PackageIdMigrator.extractYamlInlineComment(m.group(2)));
                replaced = true;
                continue;
            }
            if (m.matches() && List.of("package_id", "name", "author").contains(m.group(1))) {
                insertAfter = lines.size();
            }
            lines.add(line);
        }
        if (!replaced) {
            lines.add(insertAfter + 1, "category: " + PackageIdMigrator.yamlQuote(token));
        }
        return String.join(eol, lines) + eol;
    }

    /** Inserts a top-level {@code category} after {@code author} in a JSON manifest. */
    private static String ensureJsonCategory(String jsonText, String token) {
        JsonObject parsed = JsonParser.parseString(jsonText).getAsJsonObject();
        JsonObject out = new JsonObject();
        boolean written = false;
        for (Map.Entry<String, JsonElement> entry : parsed.entrySet()) {
            String key = entry.getKey();
            if ("category".equals(key)) {
                out.addProperty("category", token);
                written = true;
                continue;
            }
            out.add(key, entry.getValue());
            if ("author".equals(key) && !written && !parsed.has("category")) {
                out.addProperty("category", token);
                written = true;
            }
        }
        if (!written) {
            out.addProperty("category", token);
        }
        return PRETTY_GSON.toJson(out) + "\n";
    }
}
