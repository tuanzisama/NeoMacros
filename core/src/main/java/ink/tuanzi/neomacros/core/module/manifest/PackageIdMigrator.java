package ink.tuanzi.neomacros.core.module.manifest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Migrates legacy macro folders (those without {@code package_id} in their
 * manifest) to the unified {@code <author>.<name>} package identity model on
 * first discovery: normalizes {@code author} and {@code name} to
 * {@code [a-z0-9_]{1,64}}, writes {@code package_id} back into the manifest
 * while preserving comments and other fields, renames the enclosing folder to
 * {@code package_id}, and notifies the host listener so {@code core.autoload},
 * {@code core.keybinds}, and per-script storage follow the migrated name.
 *
 * <p>Folders whose manifest already declares {@code package_id} are treated as
 * new-format manifests and are never auto-renamed; mismatches are rejected by
 * {@link MacroManifest} and {@link ink.tuanzi.neomacros.core.module.ModuleManager}.
 */
public final class PackageIdMigrator {

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static final Pattern TOP_LEVEL_KEY = Pattern.compile("^([A-Za-z0-9_-]+)\\s*:(.*)$");

    /** Callback notified after one legacy folder has been migrated on disk. */
    @FunctionalInterface
    public interface MigrationListener {
        void onMigrated(String oldName, String newName, String packageId,
                        Path oldFolder, Path newFolder);
    }

    /** Result of inspecting one script folder for legacy migration. */
    public record MigrationResult(Path folder, String oldName, String newName,
                                  String packageId, boolean migrated) {
    }

    private PackageIdMigrator() {
    }

    /**
     * Converts an arbitrary identifier into a valid {@code [a-z0-9_]{1,64}}
     * slug: lowercases, turns every non-{@code [a-z0-9]} character into
     * {@code _}, collapses runs of {@code _}, trims leading/trailing {@code _},
     * caps at 64 characters, and falls back to {@code "macro"} when empty.
     */
    public static String slug(String raw) {
        if (raw == null) {
            return "macro";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean lastUnderscore = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                lastUnderscore = false;
            } else if (!lastUnderscore && sb.length() > 0) {
                sb.append('_');
                lastUnderscore = true;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == '_') {
            end--;
        }
        if (end > 64) {
            end = 64;
            while (end > 0 && sb.charAt(end - 1) == '_') {
                end--;
            }
        }
        return end == 0 ? "macro" : sb.substring(0, end);
    }

    /**
     * Inspects {@code folder} and migrates it in place when its primary
     * manifest is legacy (lacks {@code package_id}). Throws
     * {@link ManifestParseException} when migration cannot proceed (target
     * folder conflict or filesystem error).
     */
    public static MigrationResult migrateIfNeeded(Path folder, Consumer<String> warn,
                                                  MigrationListener listener) {
        Path manifestFile = locatePrimaryManifest(folder);
        if (manifestFile == null) {
            return new MigrationResult(folder, null, null, null, false);
        }
        String fileName = manifestFile.getFileName().toString();
        String originalText;
        try {
            originalText = Files.readString(manifestFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new MigrationResult(folder, null, null, null, false);
        }

        Map<String, Object> doc = parseRawDocument(originalText, fileName);
        if (doc == null) {
            // Syntax errors are surfaced by ManifestParser.parse with full diagnostics.
            return new MigrationResult(folder, null, null, null, false);
        }

        Object existingPackageId = doc.get("package_id");
        if (existingPackageId != null && !String.valueOf(existingPackageId).trim().isEmpty()) {
            // New-format manifest: never auto-rename; strict validation handles errors.
            return new MigrationResult(folder, null, null, null, false);
        }

        Object rawNameObj = doc.get("name");
        Object rawAuthorObj = doc.get("author");
        if (rawNameObj == null || rawAuthorObj == null
                || rawNameObj instanceof Boolean || rawAuthorObj instanceof Boolean) {
            // Missing required legacy fields: let ManifestParser report them cleanly.
            return new MigrationResult(folder, null, null, null, false);
        }
        String oldName = String.valueOf(rawNameObj).trim();
        String oldAuthor = String.valueOf(rawAuthorObj).trim();
        if (oldName.isEmpty() || oldAuthor.isEmpty()) {
            return new MigrationResult(folder, null, null, null, false);
        }

        String newAuthor = slug(oldAuthor);
        String newName = slug(oldName);
        String packageId = MacroManifest.expectedPackageId(newAuthor, newName);

        Path parent = folder.getParent();
        Path targetFolder = parent == null ? folder : parent.resolve(packageId);
        boolean needRename = !folder.getFileName().toString().equals(packageId);

        if (needRename && Files.exists(targetFolder) && !isSameFileQuiet(folder, targetFolder)) {
            throw new ManifestParseException("cannot migrate legacy folder '" + folder.getFileName()
                    + "' to '" + packageId + "': target folder '" + packageId
                    + "' already exists (conflict with existing macro)");
        }

        String rewritten = fileName.endsWith(".json")
                ? rewriteJsonManifest(originalText, packageId, newName, newAuthor)
                : rewriteYamlManifest(originalText, packageId, newName, newAuthor);

        try {
            Files.writeString(manifestFile, rewritten, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ManifestParseException("cannot migrate legacy manifest in '"
                    + folder.getFileName() + "': " + e.getMessage(), e);
        }

        Path finalFolder = folder;
        if (needRename) {
            try {
                moveFolderExactCase(folder, targetFolder);
                finalFolder = targetFolder;
            } catch (IOException e) {
                // Roll back the manifest file so disk stays consistent on locked-folder failures.
                try {
                    Files.writeString(manifestFile, originalText, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
                throw new ManifestParseException("cannot rename legacy folder '"
                        + folder.getFileName() + "' to '" + packageId + "': " + e.getMessage()
                        + " (close any program using this folder, rename it to '" + packageId
                        + "', and add package_id: " + packageId + " to " + fileName + ")", e);
            }
        }

        if (warn != null) {
            warn.accept("migrated legacy macro '" + oldName + "' (" + folder.getFileName()
                    + ") -> '" + packageId + "'");
        }
        if (listener != null) {
            listener.onMigrated(oldName, newName, packageId, folder, finalFolder);
        }
        return new MigrationResult(finalFolder, oldName, newName, packageId, true);
    }

    /**
     * Updates top-level {@code package_id}, {@code name}, and {@code author}
     * inside a YAML manifest while preserving comments, blank lines, and all
     * other keys/sections.
     */
    public static String rewriteYamlManifest(String yamlText, String packageId,
                                             String name, String author) {
        String eol = yamlText.contains("\r\n") ? "\r\n" : "\n";
        boolean trailingNewline = yamlText.endsWith("\n") || yamlText.endsWith("\r");
        String[] rawLines = yamlText.split("\r?\n", -1);
        int limit = trailingNewline && rawLines.length > 0 && rawLines[rawLines.length - 1].isEmpty()
                ? rawLines.length - 1 : rawLines.length;

        List<String> lines = new ArrayList<>(limit + 3);
        int packageIdIdx = -1;
        int nameIdx = -1;
        int authorIdx = -1;
        int firstNonCommentIdx = -1;

        for (int i = 0; i < limit; i++) {
            String line = rawLines[i];
            String trimmed = line.trim();
            if (firstNonCommentIdx < 0 && !trimmed.isEmpty() && !trimmed.startsWith("#")) {
                firstNonCommentIdx = i;
            }
            Matcher m = TOP_LEVEL_KEY.matcher(line);
            if (m.matches()) {
                String key = m.group(1);
                String rest = m.group(2);
                String inlineComment = extractYamlInlineComment(rest);
                if ("package_id".equals(key)) {
                    packageIdIdx = i;
                    lines.add("package_id: " + yamlQuote(packageId) + inlineComment);
                    continue;
                }
                if ("name".equals(key)) {
                    nameIdx = i;
                    lines.add("name: " + yamlQuote(name) + inlineComment);
                    continue;
                }
                if ("author".equals(key)) {
                    authorIdx = i;
                    lines.add("author: " + yamlQuote(author) + inlineComment);
                    continue;
                }
            }
            lines.add(line);
        }

        int insertAt = nameIdx >= 0 ? nameIdx : (firstNonCommentIdx >= 0 ? firstNonCommentIdx : 0);
        if (packageIdIdx < 0) {
            lines.add(insertAt, "package_id: " + yamlQuote(packageId));
            if (nameIdx >= insertAt) {
                nameIdx++;
            }
            if (authorIdx >= insertAt) {
                authorIdx++;
            }
            insertAt++;
        }
        if (nameIdx < 0) {
            lines.add(insertAt, "name: " + yamlQuote(name));
            if (authorIdx >= insertAt) {
                authorIdx++;
            }
            insertAt++;
        }
        if (authorIdx < 0) {
            lines.add(insertAt, "author: " + yamlQuote(author));
        }

        return String.join(eol, lines) + eol;
    }

    /** Rewrites a JSON manifest placing {@code package_id} first and preserving all other keys. */
    public static String rewriteJsonManifest(String jsonText, String packageId,
                                             String name, String author) {
        JsonObject parsed = JsonParser.parseString(jsonText).getAsJsonObject();
        JsonObject out = new JsonObject();
        out.addProperty("package_id", packageId);
        out.addProperty("name", name);
        if (parsed.has("version")) {
            out.add("version", parsed.get("version"));
        }
        out.addProperty("author", author);
        for (Map.Entry<String, JsonElement> entry : parsed.entrySet()) {
            String key = entry.getKey();
            if ("package_id".equals(key) || "name".equals(key)
                    || "version".equals(key) || "author".equals(key)) {
                continue;
            }
            out.add(key, entry.getValue());
        }
        return PRETTY_GSON.toJson(out) + "\n";
    }

    /** Manifest files in the order a folder without {@code package_id} is read: the pre-0.9 YAML first. */
    private static final List<String> MANIFEST_ORDER = List.of(
            ManifestParser.LEGACY_FILE_NAME, ManifestParser.FILE_NAME);

    /** The highest-priority manifest file in {@code folder}, or null when none exists. */
    static Path locatePrimaryManifest(Path folder) {
        for (String candidate : MANIFEST_ORDER) {
            Path file = folder.resolve(candidate);
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }

    /** Parses a manifest into a raw string-keyed document, or null when malformed. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseRawDocument(String text, String fileName) {
        try {
            if (fileName.endsWith(".json")) {
                JsonElement el = JsonParser.parseString(text);
                if (!el.isJsonObject()) {
                    return null;
                }
                Map<String, Object> map = new java.util.LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
                    JsonElement v = e.getValue();
                    if (v != null && v.isJsonPrimitive()) {
                        var p = v.getAsJsonPrimitive();
                        map.put(e.getKey(), p.isBoolean() ? p.getAsBoolean() : p.getAsString());
                    } else {
                        map.put(e.getKey(), v);
                    }
                }
                return map;
            }
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
            if (loaded instanceof Map<?, ?> raw) {
                Map<String, Object> map = new java.util.LinkedHashMap<>();
                for (Map.Entry<?, ?> e : raw.entrySet()) {
                    if (e.getKey() != null) {
                        map.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                return map;
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Moves {@code source} to {@code target}, handling case-only renames on Windows/macOS. */
    private static void moveFolderExactCase(Path source, Path target) throws IOException {
        if (Files.exists(target) && isSameFileQuiet(source, target)) {
            Path intermediate = source.getParent().resolve(".nm-migrate-" + UUID.randomUUID());
            Files.move(source, intermediate);
            try {
                Files.move(intermediate, target);
            } catch (IOException e) {
                try {
                    Files.move(intermediate, source);
                } catch (IOException ignored) {
                }
                throw e;
            }
        } else {
            Files.move(source, target);
        }
    }

    private static boolean isSameFileQuiet(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    /** Preserves trailing `# ...` YAML comments after a scalar value. */
    static String extractYamlInlineComment(String rest) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '\\' && inDouble && i + 1 < rest.length()) {
                i++;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '#' && !inSingle && !inDouble) {
                if (i == 0 || Character.isWhitespace(rest.charAt(i - 1))) {
                    int start = i;
                    while (start > 0 && rest.charAt(start - 1) == ' ') {
                        start--;
                    }
                    return rest.substring(start);
                }
            }
        }
        return "";
    }

    static String yamlQuote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
