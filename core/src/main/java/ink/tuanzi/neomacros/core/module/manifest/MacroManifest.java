package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.version.SemverRange;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The parsed {@code neomacro.json} declaration of one package folder. The
 * manifest answers only "what is it and what does it need": identity, the
 * code entry and its public face, dependencies and compatibility. No
 * trigger lives here — packages register keys and events in code.
 *
 * <p>{@code package_id}, {@code name}, {@code version}, and {@code author}
 * are required; {@code author} and {@code name} must match
 * {@code [a-z0-9_]{1,64}} and {@code package_id} must equal
 * {@code <author>.<name>}.</p>
 *
 * @param packageId     globally unique package id {@code <author>.<name>}; the runtime key
 * @param name          display name ({@code [a-z0-9_]{1,64}}), unique within its author only
 * @param version       package version string
 * @param author        author slug ({@code [a-z0-9_]{1,64}})
 * @param description   short summary, empty when absent
 * @param license       license identifier, empty when absent
 * @param homepage      project page URL, empty when absent
 * @param supportURL    issue/support URL, empty when absent
 * @param main          entry module relative to the folder; empty means {@code index.js}
 * @param exports       importable subpaths ({code "."} is the main entry); empty = npm's
 *                      old-style "anything in the package is importable"
 * @param lifecycle     when the host loads the package; defaults to {@code world}
 * @param dependencies  code dependencies: package id to version range (and optional source URL)
 * @param services      service dependencies, same shape
 * @param engines       compatibility ranges; both empty when absent
 * @param permissions   declared capabilities feeding the trust gate
 * @param keywords      tags for the marketplace and the sidebar
 */
public record MacroManifest(String packageId, String name, String version, String author,
                            String description, String license, String homepage, String supportURL,
                            String main, Map<String, String> exports, ScriptMeta.Lifecycle lifecycle,
                            Map<String, Dependency> dependencies, Map<String, Dependency> services,
                            Engines engines, List<String> permissions, List<String> keywords) {

    /** Allowed slug grammar for {@code author} and {@code name}. */
    public static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9_]{1,64}$");

    /** Allowed grammar for {@code package_id} ({@code <author>.<name>}). */
    public static final Pattern PACKAGE_ID_PATTERN = Pattern.compile("^[a-z0-9_]{1,64}\\.[a-z0-9_]{1,64}$");

    /** Top-level keys in the order the host writes them (parsers accept any order). */
    public static final List<String> FIELD_ORDER = List.of(
            "package_id", "name", "version", "author", "description", "license", "homepage",
            "supportURL", "main", "exports", "lifecycle", "dependencies", "services", "engines",
            "permissions", "keywords");

    /** One dependency: a version range plus the source to fetch it from when it is not the default one. */
    public record Dependency(String range, String url) {

        /** A dependency of the default official source. */
        public static Dependency of(String range) {
            return new Dependency(range, "");
        }
    }

    /** Compatibility: a NeoMacros range and the Minecraft versions the package runs on. */
    public record Engines(String neomacros, List<String> minecraft) {

        /** No compatibility declared. */
        public static final Engines EMPTY = new Engines("", List.of());
    }

    /** Returns whether {@code value} is a valid {@code author} or {@code name} slug. */
    public static boolean isValidSlug(String value) {
        return value != null && SLUG_PATTERN.matcher(value).matches();
    }

    /** Returns whether {@code value} is a valid {@code <author>.<name>} package id. */
    public static boolean isValidPackageId(String value) {
        return value != null && PACKAGE_ID_PATTERN.matcher(value).matches();
    }

    /** Composes the canonical package id from validated {@code author} and {@code name}. */
    public static String expectedPackageId(String author, String name) {
        return author + "." + name;
    }

    /**
     * Builds and validates a manifest from a parsed {@code neomacro.json}
     * document. Throws {@link ManifestParseException} when a required field
     * is missing or not a string, a value is malformed, or a dependency,
     * range, or path is invalid; unknown fields warn but do not reject.
     */
    public static MacroManifest from(Map<String, Object> document, String source,
                                     Consumer<String> warn) {
        List<String> problems = new ArrayList<>();
        String packageId = requiredString(document, "package_id", source, problems);
        String name = requiredString(document, "name", source, problems);
        String version = requiredString(document, "version", source, problems);
        String author = requiredString(document, "author", source, problems);
        if (!problems.isEmpty()) {
            throw new ManifestParseException(source + ": " + String.join("; ", problems));
        }
        validateSlug(author, "author", source);
        validateSlug(name, "name", source);
        if (!isValidPackageId(packageId)) {
            throw new ManifestParseException(source + ": package_id '" + packageId
                    + "' must match '<author>.<name>' using only lowercase letters, digits, and underscores");
        }
        String expected = expectedPackageId(author, name);
        if (!packageId.equals(expected)) {
            throw new ManifestParseException(source + ": package_id '" + packageId
                    + "' does not match '<author>.<name>' ('" + expected + "')");
        }
        for (String field : document.keySet()) {
            if (!FIELD_ORDER.contains(field)) {
                warn.accept(source + ": unknown field '" + field + "' ignored");
            }
        }
        return new MacroManifest(
                packageId,
                name,
                version,
                author,
                optionalString(document, "description", source),
                optionalString(document, "license", source),
                optionalString(document, "homepage", source),
                optionalString(document, "supportURL", source),
                optionalString(document, "main", source),
                parseExports(document.get("exports"), source),
                parseLifecycle(document.get("lifecycle"), source),
                parseDependencies(document.get("dependencies"), "dependencies", packageId, source),
                parseDependencies(document.get("services"), "services", packageId, source),
                parseEngines(document.get("engines"), source),
                stringList(document.get("permissions"), source, "permissions", true),
                stringList(document.get("keywords"), source, "keywords", false));
    }

    /** The declared permissions; never null. */
    public List<String> permissions() {
        return permissions == null ? List.of() : permissions;
    }

    /** The keywords; never null. */
    public List<String> keywords() {
        return keywords == null ? List.of() : keywords;
    }

    /** The {@code exports} subpaths; empty when undeclared. */
    public Map<String, String> exportsOrEmpty() {
        return exports == null ? Map.of() : exports;
    }

    /** The code dependencies; never null. */
    public Map<String, Dependency> dependencies() {
        return dependencies == null ? Map.of() : dependencies;
    }

    /** The service dependencies; never null. */
    public Map<String, Dependency> services() {
        return services == null ? Map.of() : services;
    }

    /** The compatibility declaration; never null. */
    public Engines enginesOrEmpty() {
        return engines == null ? Engines.EMPTY : engines;
    }

    /** When the host loads the package; {@code world} when undeclared. */
    public ScriptMeta.Lifecycle lifecycleOrDefault() {
        return lifecycle == null ? ScriptMeta.Lifecycle.WORLD : lifecycle;
    }

    /**
     * Serializes the manifest as the host writes it: strict JSON with a
     * 2-space indent, keys in {@link #FIELD_ORDER} order, and optional
     * fields omitted when empty.
     */
    public String toJson() {
        return ManifestJson.write(this);
    }

    private static ScriptMeta.Lifecycle parseLifecycle(Object value, String source) {
        if (value == null) {
            return ScriptMeta.Lifecycle.WORLD;
        }
        if (!(value instanceof String text)) {
            throw new ManifestParseException(source + ": field 'lifecycle' must be a JSON string"
                    + " (always, world, or manual)");
        }
        String token = text.trim().toLowerCase(Locale.ROOT);
        for (ScriptMeta.Lifecycle lifecycle : ScriptMeta.Lifecycle.values()) {
            if (lifecycle.name().equalsIgnoreCase(token)) {
                return lifecycle;
            }
        }
        throw new ManifestParseException(source + ": lifecycle '" + text
                + "' must be one of always, world, manual");
    }

    private static Map<String, String> parseExports(Object value, String source) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new ManifestParseException(source + ": 'exports' must be an object mapping"
                    + " subpaths to files");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String subpath = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof String file) || file.isBlank()) {
                throw new ManifestParseException(source + ": exports['" + subpath
                        + "'] must be a package-relative file path");
            }
            if (escapesPackage(file)) {
                throw new ManifestParseException(source + ": exports['" + subpath
                        + "'] escapes the package folder");
            }
            out.put(subpath, file);
        }
        return Map.copyOf(out);
    }

    /** Whether a package-relative path points outside the package folder. */
    static boolean escapesPackage(String relative) {
        String normalized = relative.replace('\\', '/').trim();
        if (normalized.startsWith("/") || normalized.contains(":/")
                || normalized.startsWith("\\\\")) {
            return true;
        }
        int depth = 0;
        for (String segment : normalized.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                depth--;
                if (depth < 0) {
                    return true;
                }
            } else {
                depth++;
            }
        }
        return false;
    }

    private static Map<String, Dependency> parseDependencies(Object value, String field,
                                                             String packageId, String source) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new ManifestParseException(source + ": '" + field
                    + "' must be an object mapping package id to version range");
        }
        Map<String, Dependency> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String id = String.valueOf(entry.getKey());
            if (!isValidPackageId(id)) {
                throw new ManifestParseException(source + ": " + field + " key '" + id
                        + "' must be a <author>.<name> package id");
            }
            if (id.equals(packageId)) {
                throw new ManifestParseException(source + ": " + field + " must not reference the"
                        + " package itself ('" + id + "')");
            }
            Dependency dependency = parseDependency(entry.getValue(), field, id, source);
            try {
                SemverRange.parse(dependency.range());
            } catch (IllegalArgumentException e) {
                throw new ManifestParseException(source + ": '" + id + "': '" + dependency.range()
                        + "' is not a valid range (npm semver: ^1.2.0, ~1.2, >=1.0.0 <2.0.0, 1.x, *)");
            }
            if (!dependency.url().isEmpty() && !dependency.url().matches("^https?://.+")) {
                throw new ManifestParseException(source + ": '" + id
                        + "'.url must be an http(s) marketplace index URL");
            }
            out.put(id, dependency);
        }
        return Map.copyOf(out);
    }

    /** The short form (a bare range) or the long form ({@code {version, url?}}). */
    private static Dependency parseDependency(Object value, String field, String id, String source) {
        if (value instanceof String range) {
            return Dependency.of(range.trim());
        }
        if (value instanceof Map<?, ?> map) {
            Object version = map.get("version");
            if (!(version instanceof String range) || range.isBlank()) {
                throw new ManifestParseException(source + ": '" + id
                        + "'.version must be a version range string");
            }
            Object url = map.get("url");
            String urlText = url == null ? "" : (url instanceof String text ? text.trim() : "");
            if (url != null && urlText.isEmpty()) {
                throw new ManifestParseException(source + ": '" + id
                        + "'.url must be an http(s) marketplace index URL");
            }
            return new Dependency(range.trim(), urlText);
        }
        throw new ManifestParseException(source + ": '" + id + "' in '" + field
                + "' must be a version range string or {version, url}");
    }

    private static Engines parseEngines(Object value, String source) {
        if (value == null) {
            return Engines.EMPTY;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new ManifestParseException(source + ": 'engines' must be an object"
                    + " ({neomacros, minecraft})");
        }
        String neomacros = "";
        Object mod = map.get("neomacros");
        if (mod != null) {
            if (!(mod instanceof String text)) {
                throw new ManifestParseException(source + ": 'engines.neomacros' must be a version"
                        + " range string");
            }
            try {
                SemverRange.parse(text.trim());
            } catch (IllegalArgumentException e) {
                throw new ManifestParseException(source + ": engines.neomacros '" + text
                        + "' is not a valid range (npm semver: ^1.2.0, ~1.2, >=1.0.0 <2.0.0, 1.x, *)");
            }
            neomacros = text.trim();
        }
        List<String> minecraft = new ArrayList<>();
        Object mc = map.get("minecraft");
        if (mc instanceof String wildcard) {
            minecraft.add(wildcard.trim());
        } else if (mc instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof String wildcard)) {
                    throw new ManifestParseException(source + ": engines.minecraft must be a version"
                            + " wildcard or a list of them (26.*, [26.1, 26.2])");
                }
                minecraft.add(wildcard.trim());
            }
        } else if (mc != null) {
            throw new ManifestParseException(source + ": engines.minecraft must be a version"
                    + " wildcard or a list of them (26.*, [26.1, 26.2])");
        }
        for (String wildcard : minecraft) {
            if (wildcard.isEmpty()) {
                throw new ManifestParseException(source + ": engines.minecraft must not be empty");
            }
        }
        return new Engines(neomacros, List.copyOf(minecraft));
    }

    private static String requiredString(Map<String, Object> document, String field, String source,
                                         List<String> problems) {
        Object value = document.get(field);
        if (value == null) {
            problems.add("missing required field '" + field + "'");
            return "";
        }
        if (!(value instanceof String text)) {
            problems.add("field '" + field + "' must be a JSON string (quote the value)");
            return "";
        }
        if (text.trim().isEmpty()) {
            problems.add("field '" + field + "' must not be empty");
        }
        return text.trim();
    }

    private static void validateSlug(String value, String field, String source) {
        if (!isValidSlug(value)) {
            throw new ManifestParseException(source + ": field '" + field + "' ('" + value
                    + "') must be 1-64 characters of lowercase letters, digits, and underscores ([a-z0-9_])");
        }
    }

    private static String optionalString(Map<String, Object> document, String field, String source) {
        Object value = document.get(field);
        if (value == null) {
            return "";
        }
        if (!(value instanceof String text)) {
            throw new ManifestParseException(source + ": field '" + field
                    + "' must be a JSON string");
        }
        return text.trim();
    }

    private static List<String> stringList(Object value, String source, String field,
                                           boolean lowercase) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new ManifestParseException(source + ": '" + field + "' must be an array of strings");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text)) {
                throw new ManifestParseException(source + ": '" + field
                        + "' must be an array of strings");
            }
            String trimmed = lowercase ? text.trim().toLowerCase(Locale.ROOT) : text.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }
}
