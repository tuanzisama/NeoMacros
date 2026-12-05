package ink.tuanzi.neomacros.core.module.legacy;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParseException;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;

/**
 * Read-only knowledge of the pre-0.9 manifest formats. It is the only place
 * in the runtime that still understands YAML manifests, the {@code config}
 * block, and the three macro types — and it only produces the facts the
 * migrator and the "needs migration" listing need. Nothing here executes.
 *
 * <p>Two packages are legacy: a folder holding {@code neomacro.yml}
 * (whatever its content), and a {@code neomacro.json} whose top level
 * carries one of the old behavior fields. Together with
 * {@link LegacyMigrator} this package can be deleted wholesale once the
 * last package is migrated.</p>
 */
public final class LegacyManifestParser {

    /** The top-level keys that only an old-format JSON manifest can carry. */
    public static final Set<String> LEGACY_FIELDS = Set.of(
            "config", "category", "key", "events", "on", "modifiers", "autostart");

    /** The keypress edges the old manifest accepted. */
    private static final List<String> EDGES = List.of("keydown", "keyup", "keypress");

    /** The modifiers the old manifest accepted. */
    private static final List<String> MODIFIERS = List.of("ctrl", "shift", "alt");

    /** Which of the three old macro types the package was written for. */
    public enum Kind {
        KEYPRESS, EVENT, SERVICES;

        /** The lifecycle the old runtime gave this type when the manifest did not override it. */
        public ScriptMeta.Lifecycle defaultLifecycle() {
            return this == SERVICES ? ScriptMeta.Lifecycle.ALWAYS : ScriptMeta.Lifecycle.WORLD;
        }

        /** The wire token of the old type ({@code keypress} / {@code event} / {@code services}). */
        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * What the old manifest declared, beyond identity.
     *
     * @param kind       the old macro type (declared, or inferred from the config block)
     * @param on         the keypress edge ({@code keydown}/{@code keyup}/{@code keypress});
     *                   {@code keypress} (the old default) when undeclared
     * @param key        the suggested key ({@code config.keypress.key_code}); empty when undeclared
     * @param modifiers  the modifiers the keypress required
     * @param events     the event names the old runtime auto-subscribed
     * @param autostart  the services autostart hint; null when undeclared (meaning true)
     * @param lifecycle  the lifecycle the old runtime would have applied
     */
    public record LegacyFacts(Kind kind, String on, String key, List<String> modifiers,
                              List<String> events, Boolean autostart,
                              ScriptMeta.Lifecycle lifecycle) {

        /** Whether the old package was switched off by its own manifest. */
        public boolean startsDisabled() {
            return Boolean.FALSE.equals(autostart);
        }
    }

    /** One legacy folder as the migrator needs it: the identity, the facts, and the original text. */
    public record LegacyPackage(Path manifestFile, String manifestText, MacroManifest identity,
                                LegacyFacts facts) {

        /** The file name of the old manifest ({@code neomacro.yml} or an old-style {@code neomacro.json}). */
        public String manifestFileName() {
            return manifestFile.getFileName().toString();
        }
    }

    private LegacyManifestParser() {
    }

    /** Whether the old YAML manifest is present in {@code folder}. */
    public static boolean hasLegacyYaml(Path folder) {
        return Files.isRegularFile(folder.resolve(ManifestParser.LEGACY_FILE_NAME));
    }

    /** Whether a parsed {@code neomacro.json} document carries an old behavior field. */
    public static boolean hasLegacyFields(Map<String, Object> document) {
        for (String field : LEGACY_FIELDS) {
            if (document.containsKey(field)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the legacy package in {@code folder}: the YAML manifest wins
     * over a JSON one, exactly as the old runtime resolved them. Identity is
     * validated with the same rules as a new manifest; a manifest that does
     * not parse or validate is a {@link ManifestParseException} (such a
     * package belongs in the error list, not the migration list).
     */
    public static LegacyPackage read(Path folder) {
        Path yaml = folder.resolve(ManifestParser.LEGACY_FILE_NAME);
        Path file = Files.isRegularFile(yaml) ? yaml : folder.resolve(ManifestParser.FILE_NAME);
        String fileName = file.getFileName().toString();
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ManifestParseException(fileName + ": cannot read manifest: " + e.getMessage(), e);
        }
        Map<String, Object> document = fileName.endsWith(".yml")
                ? parseYaml(text, fileName) : parseJson(text, fileName);
        return packageOf(file, text, document, fileName);
    }

    /**
     * The legacy package of one parsed document. Its identity carries the
     * lifecycle the old runtime would have applied, so the lists show when
     * the package used to load.
     */
    private static LegacyPackage packageOf(Path file, String text, Map<String, Object> document,
                                           String fileName) {
        LegacyFacts facts = factsOf(document, fileName);
        return new LegacyPackage(file, text,
                identityOf(document, fileName, facts.lifecycle()), facts);
    }

    /** The identity of a legacy document as a manifest with every new-format field empty. */
    private static MacroManifest identityOf(Map<String, Object> document, String fileName,
                                           ScriptMeta.Lifecycle lifecycle) {
        List<String> problems = new ArrayList<>();
        String packageId = required(document, "package_id", fileName, problems);
        String name = required(document, "name", fileName, problems);
        String version = required(document, "version", fileName, problems);
        String author = required(document, "author", fileName, problems);
        if (!problems.isEmpty()) {
            throw new ManifestParseException(fileName + ": " + String.join("; ", problems));
        }
        if (!MacroManifest.isValidSlug(author)) {
            throw new ManifestParseException(fileName + ": field 'author' ('" + author
                    + "') must be 1-64 characters of lowercase letters, digits, and underscores ([a-z0-9_])");
        }
        if (!MacroManifest.isValidSlug(name)) {
            throw new ManifestParseException(fileName + ": field 'name' ('" + name
                    + "') must be 1-64 characters of lowercase letters, digits, and underscores ([a-z0-9_])");
        }
        String expected = MacroManifest.expectedPackageId(author, name);
        if (!packageId.equals(expected)) {
            throw new ManifestParseException(fileName + ": package_id '" + packageId
                    + "' does not match '<author>.<name>' ('" + expected + "')");
        }
        return new MacroManifest(packageId, name, version, author,
                text(document.get("description")), text(document.get("license")),
                text(document.get("homepage")), text(document.get("supportURL")),
                text(document.get("main")), Map.of(), lifecycle,
                Map.of(), Map.of(), MacroManifest.Engines.EMPTY,
                strings(document.get("permissions"), fileName, "permissions"), List.of());
    }

    /** The behavior the old manifest declared. */
    private static LegacyFacts factsOf(Map<String, Object> document, String fileName) {
        Map<String, Object> config = section(document.get("config"), fileName, "config");
        Map<String, Object> keypress = section(config.get("keypress"), fileName, "config.keypress");
        Map<String, Object> event = section(config.get("event"), fileName, "config.event");
        Map<String, Object> service = section(config.get("service"), fileName, "config.service");

        Kind kind = inferKind(document, keypress, event, fileName);

        String on = text(keypress.get("on"));
        if (!on.isEmpty() && !EDGES.contains(on)) {
            throw new ManifestParseException(fileName + ": config.keypress.on must be one of"
                    + " keydown, keyup, keypress but was '" + on + "'");
        }
        // In the pre-flatten spelling a bare top-level `on` beside a `key`
        // was the keypress edge; anywhere else `on` lists event names.
        boolean topOnIsEdge = false;
        if (on.isEmpty() && document.get("key") != null && isEdge(document.get("on"))) {
            on = text(document.get("on"));
            topOnIsEdge = true;
        }
        if (on.isEmpty()) {
            on = "keypress";
        }
        String key = text(keypress.get("key_code"));
        if (key.isEmpty()) {
            key = text(keypress.get("key"));
        }
        if (key.isEmpty()) {
            key = text(keypress.get("default-key"));
        }
        if (key.isEmpty()) {
            key = text(document.get("key"));
        }
        List<String> modifiers = new ArrayList<>(strings(
                keypress.containsKey("modifiers") ? keypress.get("modifiers") : document.get("modifiers"),
                fileName, "modifiers"));
        for (String modifier : modifiers) {
            if (!MODIFIERS.contains(modifier)) {
                throw new ManifestParseException(fileName + ": modifiers must be a subset of"
                        + " ctrl, shift, alt but contained '" + modifier + "'");
            }
        }
        List<String> events = new ArrayList<>();
        Object declared = event.get("on");
        if (declared == null && document.containsKey("events")) {
            declared = document.get("events");
        } else if (declared == null && document.containsKey("on") && !topOnIsEdge) {
            declared = document.get("on");
        }
        if (declared instanceof String single && !single.trim().isEmpty()) {
            events.add(single.trim());
        } else if (declared instanceof List<?> list) {
            for (Object item : list) {
                String name = text(item);
                if (!name.isEmpty()) {
                    events.add(name);
                }
            }
        } else if (declared != null) {
            throw new ManifestParseException(fileName + ": config.event.on must be an event name"
                    + " or a list of them");
        }
        Boolean autostart = service.get("autostart") instanceof Boolean flag ? flag : null;
        ScriptMeta.Lifecycle lifecycle = kind.defaultLifecycle();
        Object override = service.get("lifecycle");
        if (override != null) {
            try {
                lifecycle = ScriptMeta.Lifecycle.valueOf(text(override).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                // The old runtime fell back to the type default for an
                // unknown token; the migration keeps that behavior.
            }
        }
        return new LegacyFacts(kind, on, key, List.copyOf(modifiers), List.copyOf(events),
                autostart, lifecycle);
    }

    private static boolean isEdge(Object value) {
        return value instanceof String text && EDGES.contains(text.trim());
    }

    /**
     * An explicit {@code category} wins; otherwise the config block decides
     * (keypress, then event), then the pre-flatten top-level spellings,
     * services last.
     */
    private static Kind inferKind(Map<String, Object> document, Map<String, Object> keypress,
                                  Map<String, Object> event, String fileName) {
        if (document.get("category") != null) {
            String token = text(document.get("category")).toLowerCase(Locale.ROOT);
            for (Kind kind : Kind.values()) {
                if (kind.token().equals(token)) {
                    return kind;
                }
            }
            throw new ManifestParseException(fileName + ": field 'category' ('" + token
                    + "') must be one of keypress, event, services");
        }
        if (!keypress.isEmpty()) {
            return Kind.KEYPRESS;
        }
        if (!event.isEmpty()) {
            return Kind.EVENT;
        }
        if (document.get("key") != null) {
            return Kind.KEYPRESS;
        }
        if (document.containsKey("events") || document.containsKey("on")) {
            return Kind.EVENT;
        }
        return Kind.SERVICES;
    }

    /** One mapping of the old manifest; an absent one reads as empty. */
    private static Map<String, Object> section(Object value, String fileName, String field) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new ManifestParseException(fileName + ": '" + field + "' must be a mapping");
        }
        return stringKeyed(map);
    }

    private static Map<String, Object> parseYaml(String text, String fileName) {
        try {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
            if (!(loaded instanceof Map<?, ?> map)) {
                throw new ManifestParseException(fileName + ": manifest must be an object/mapping");
            }
            return stringKeyed(map);
        } catch (ManifestParseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ManifestParseException(fileName + ": invalid YAML: " + e.getMessage(), e);
        }
    }

    /** Old JSON manifests were read leniently; reading them stays lenient. */
    private static Map<String, Object> parseJson(String text, String fileName) {
        JsonElement element;
        try {
            element = JsonParser.parseString(text);
        } catch (RuntimeException e) {
            throw new ManifestParseException(fileName + ": invalid JSON: " + e.getMessage(), e);
        }
        if (!element.isJsonObject()) {
            throw new ManifestParseException(fileName + ": the manifest must be a JSON object");
        }
        return plain(element);
    }

    /** Converts a Gson tree into the plain values the legacy readers expect. */
    private static Map<String, Object> plain(JsonElement element) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
            JsonElement value = entry.getValue();
            Object plain = value.isJsonNull() ? null
                    : value.isJsonObject() ? plain(value)
                    : value.isJsonArray() ? array(value)
                    : value.getAsJsonPrimitive().isBoolean() ? value.getAsBoolean()
                    : value.getAsJsonPrimitive().isNumber() ? value.getAsString()
                    : value.getAsString();
            out.put(entry.getKey(), plain);
        }
        return out;
    }

    private static List<Object> array(JsonElement element) {
        List<Object> out = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            out.add(item.isJsonNull() ? null
                    : item.isJsonObject() ? plain(item)
                    : item.isJsonArray() ? array(item)
                    : item.getAsJsonPrimitive().isBoolean() ? item.getAsBoolean()
                    : item.getAsString());
        }
        return out;
    }

    /**
     * Narrows a map to string keys. YAML 1.1 resolves the bare keys
     * {@code on}/{@code off} to booleans; they are normalized back so the
     * written form survives.
     */
    private static Map<String, Object> stringKeyed(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                Object key = entry.getKey();
                if (key instanceof Boolean flag) {
                    key = flag ? "on" : "off";
                }
                out.put(String.valueOf(key), entry.getValue());
            }
        }
        return out;
    }

    private static String required(Map<String, Object> document, String field, String fileName,
                                   List<String> problems) {
        Object value = document.get(field);
        if (value == null) {
            problems.add("missing required field '" + field + "'");
            return "";
        }
        String textValue = text(value);
        if (textValue.isEmpty()) {
            problems.add("field '" + field + "' must not be empty");
        }
        return textValue;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static List<String> strings(Object value, String fileName, String field) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new ManifestParseException(fileName + ": '" + field + "' must be a list");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            String text = text(item).toLowerCase(Locale.ROOT);
            if (!text.isEmpty()) {
                out.add(text);
            }
        }
        return out;
    }

    /** Parses one legacy manifest text in memory (package inspection before anything touches disk). */
    public static LegacyPackage parseText(String text, String fileName) {
        Map<String, Object> document = fileName.endsWith(".yml")
                ? parseYaml(text, fileName) : parseJson(text, fileName);
        return packageOf(Path.of(fileName), text, document, fileName);
    }
}
