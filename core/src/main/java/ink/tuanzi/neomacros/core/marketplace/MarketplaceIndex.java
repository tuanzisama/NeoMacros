package ink.tuanzi.neomacros.core.marketplace;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Tolerant parser for the NeoMacros Marketplace Protocol v1 ({@code schema: 1})
 * source index and dynamic endpoint responses. Unknown fields are ignored,
 * relative URLs are resolved against the source index URL, {@code sha256:}
 * prefixes are stripped, and malformed individual script entries are skipped
 * via the warning sink without failing the whole source.
 */
public final class MarketplaceIndex {

    public static final int SCHEMA_VERSION = 1;
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    private MarketplaceIndex() {
    }

    /** Optional dynamic endpoints advertised by a marketplace source. */
    public record Capabilities(String searchEndpoint, String scriptEndpoint) {
        public static final Capabilities STATIC_ONLY = new Capabilities(null, null);

        public boolean supportsRemoteSearch() {
            return searchEndpoint != null && !searchEndpoint.isBlank();
        }

        public boolean supportsRemoteScript() {
            return scriptEndpoint != null && !scriptEndpoint.isBlank();
        }
    }

    /** One previewable source file advertised in a version entry. */
    public record PreviewFile(String path, String url) {
    }

    /** One downloadable {@code .tar.gz} release of a marketplace script. */
    public record VersionItem(
            String version,
            String releasedAt,
            String changelog,
            String minModVersion,
            List<String> mcVersions,
            List<String> permissions,
            String downloadUrl,
            String sha256,
            long size,
            List<PreviewFile> previewFiles,
            /** The version's direct code dependencies ({@code <id> -> <range>}). */
            Map<String, String> dependencies,
            /** The version's declared service dependencies. */
            Map<String, String> services) {

        /** The dependencies that feed the install planner (code + services, ranges only). */
        public Map<String, String> allDependencies() {
            Map<String, String> out = new java.util.LinkedHashMap<>(dependencies);
            services.forEach(out::putIfAbsent);
            return out;
        }
    }

    /**
     * One script listing in a marketplace source; {@code id} is the canonical
     * {@code package_id}. {@code category} is the source's own free-form label
     * (empty when absent): packages have no category any more, so the value is
     * passed through for display and never validated.
     */
    public record ScriptItem(
            String id,
            String title,
            String summary,
            String author,
            String category,
            List<String> tags,
            String license,
            String homepage,
            String supportURL,
            String icon,
            String readmeUrl,
            String readme,
            long downloads,
            Double rating,
            String updatedAt,
            String latestVersion,
            List<String> keywords,
            List<VersionItem> versions) {

        /** Returns the version matching {@code version}, or the latest version when null/blank. */
        public VersionItem resolveVersion(String requested) {
            if (versions == null || versions.isEmpty()) {
                return null;
            }
            if (requested != null && !requested.isBlank()) {
                for (VersionItem item : versions) {
                    if (requested.equals(item.version())) {
                        return item;
                    }
                }
                return null;
            }
            if (latestVersion != null && !latestVersion.isBlank()) {
                for (VersionItem item : versions) {
                    if (latestVersion.equals(item.version())) {
                        return item;
                    }
                }
            }
            return versions.get(0);
        }
    }

    /** Parsed marketplace source index document. */
    public record Index(
            int schema,
            String id,
            String name,
            String description,
            String homepage,
            String icon,
            String updated,
            Capabilities capabilities,
            List<ScriptItem> scripts) {
    }

    /** Parsed response from a dynamic {@code capabilities.searchEndpoint}. */
    public record RemoteSearchPage(List<ScriptItem> scripts, int total) {
    }

    /**
     * Parses one source index JSON payload. Throws
     * {@link IllegalArgumentException} when the root document is not valid
     * schema v1 JSON; individual malformed script entries are warned and skipped.
     */
    public static Index parse(String json, String sourceUrl, Consumer<String> warn) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("empty marketplace index");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("malformed marketplace index JSON: " + e.getMessage(), e);
        }
        if (!parsed.isJsonObject()) {
            throw new IllegalArgumentException("marketplace index must be a JSON object");
        }
        JsonObject root = parsed.getAsJsonObject();
        int schema = intOr(root, "schema", -1);
        if (schema != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported marketplace schema: " + schema
                    + " (expected " + SCHEMA_VERSION + ")");
        }
        URI baseUri = safeBaseUri(sourceUrl);
        String id = stringOr(root, "id", "");
        String name = stringOr(root, "name", id.isEmpty() ? "Marketplace" : id);
        String description = stringOr(root, "description", "");
        String homepage = resolveHttpUrl(baseUri, stringOr(root, "homepage", ""));
        String icon = resolveHttpUrl(baseUri, stringOr(root, "icon", ""));
        String updated = stringOr(root, "updated", "");
        Capabilities caps = parseCapabilities(root.get("capabilities"), baseUri);

        List<ScriptItem> scripts = new ArrayList<>();
        JsonElement scriptsEl = root.get("scripts");
        if (scriptsEl != null && scriptsEl.isJsonArray()) {
            Set<String> seenIds = new LinkedHashSet<>();
            for (JsonElement element : scriptsEl.getAsJsonArray()) {
                if (!element.isJsonObject()) {
                    continue;
                }
                ScriptItem item = parseScriptObject(element.getAsJsonObject(), baseUri, warn);
                if (item != null && seenIds.add(item.id())) {
                    scripts.add(item);
                }
            }
        }
        return new Index(schema, id, name, description, homepage, icon, updated, caps, List.copyOf(scripts));
    }

    /** Parses a remote search response ({@code {"scripts":[...], "total":N}} or {@code {"items":[...]}}). */
    public static RemoteSearchPage parseRemoteSearch(String json, String baseUrl, Consumer<String> warn) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        URI baseUri = safeBaseUri(baseUrl);
        JsonElement listEl = root.has("scripts") ? root.get("scripts") : root.get("items");
        List<ScriptItem> scripts = new ArrayList<>();
        if (listEl != null && listEl.isJsonArray()) {
            for (JsonElement el : listEl.getAsJsonArray()) {
                if (el.isJsonObject()) {
                    ScriptItem item = parseScriptObject(el.getAsJsonObject(), baseUri, warn);
                    if (item != null) {
                        scripts.add(item);
                    }
                }
            }
        }
        int total = intOr(root, "total", scripts.size());
        return new RemoteSearchPage(List.copyOf(scripts), Math.max(total, scripts.size()));
    }

    /** Parses one single-script detail response from a remote {@code scriptEndpoint}. */
    public static ScriptItem parseRemoteScript(String json, String baseUrl, Consumer<String> warn) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonObject target = root.has("script") && root.get("script").isJsonObject()
                ? root.getAsJsonObject("script") : root;
        return parseScriptObject(target, safeBaseUri(baseUrl), warn);
    }

    private static Capabilities parseCapabilities(JsonElement el, URI baseUri) {
        if (el == null || !el.isJsonObject()) {
            return Capabilities.STATIC_ONLY;
        }
        JsonObject obj = el.getAsJsonObject();
        String search = resolveTemplateUrl(baseUri, stringOr(obj, "searchEndpoint", ""));
        String script = resolveTemplateUrl(baseUri, stringOr(obj, "scriptEndpoint", ""));
        return new Capabilities(search.isEmpty() ? null : search, script.isEmpty() ? null : script);
    }

    /**
     * Tolerant dependency map: npm short form ({@code "id": "^1.0.0"}) and
     * long form ({@code "id": {"version": "^1.0.0", "url": …}}); a wrong shape
     * warns and drops the field (the planner falls back to unpacking the
     * archive's manifest).
     */
    private static Map<String, String> parseDependencyMap(JsonElement el, Consumer<String> warn) {
        Map<String, String> out = new LinkedHashMap<>();
        if (el == null || !el.isJsonObject()) {
            return out;
        }
        for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
            String id = entry.getKey();
            JsonElement value = entry.getValue();
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                out.put(id, value.getAsString());
            } else if (value.isJsonObject()) {
                JsonObject longForm = value.getAsJsonObject();
                JsonElement version = longForm.get("version");
                if (version != null && version.isJsonPrimitive()) {
                    out.put(id, version.getAsString());
                } else {
                    warn(warn, "dependency '" + id + "' has no version range; ignoring");
                }
            } else {
                warn(warn, "dependency '" + id + "' has an unsupported shape; ignoring");
            }
        }
        return out;
    }

    private static ScriptItem parseScriptObject(JsonObject obj, URI baseUri, Consumer<String> warn) {
        String id = stringOr(obj, "id", "");
        if (!MacroManifest.isValidPackageId(id)) {
            warn(warn, "skipping marketplace script with invalid package id '" + id + "'");
            return null;
        }
        String category = stringOr(obj, "category", "").toLowerCase(Locale.ROOT);
        String author = stringOr(obj, "author", id.substring(0, id.indexOf('.')));
        String title = stringOr(obj, "title", id.substring(id.indexOf('.') + 1));
        String summary = stringOr(obj, "summary", "");
        List<String> tags = stringList(obj.get("tags"), true);
        List<String> keywords = stringList(obj.get("keywords"), true);
        String license = stringOr(obj, "license", "");
        String homepage = resolveHttpUrl(baseUri, stringOr(obj, "homepage", ""));
        String supportURL = resolveHttpUrl(baseUri, stringOr(obj, "supportURL", ""));
        String icon = resolveHttpUrl(baseUri, stringOr(obj, "icon", ""));
        String readmeUrl = resolveHttpUrl(baseUri, stringOr(obj, "readmeUrl", ""));
        String readme = nullableString(obj, "readme");
        long downloads = Math.max(0L, longOr(obj, "downloads", 0L));
        Double rating = doubleOrNull(obj, "rating");
        String updatedAt = stringOr(obj, "updatedAt", "");

        List<VersionItem> versions = new ArrayList<>();
        JsonElement versionsEl = obj.get("versions");
        if (versionsEl != null && versionsEl.isJsonArray()) {
            for (JsonElement el : versionsEl.getAsJsonArray()) {
                if (el.isJsonObject()) {
                    VersionItem v = parseVersion(el.getAsJsonObject(), baseUri, id, warn);
                    if (v != null) {
                        versions.add(v);
                    }
                }
            }
        }
        if (versions.isEmpty()) {
            warn(warn, "skipping marketplace script '" + id + "' with no valid versions");
            return null;
        }
        // Sort newest SemVer first so index order is consistent.
        versions.sort((a, b) -> ScriptVersionCompat.compareVersions(b.version(), a.version()));
        String declaredLatest = stringOr(obj, "latestVersion", "");
        String latest = !declaredLatest.isEmpty()
                && versions.stream().anyMatch(v -> v.version().equals(declaredLatest))
                ? declaredLatest : versions.get(0).version();
        if (updatedAt.isEmpty()) {
            updatedAt = versions.get(0).releasedAt();
        }
        return new ScriptItem(
                id, title, summary, author, category, tags, license,
                homepage, supportURL, icon, readmeUrl, readme, downloads, rating,
                updatedAt, latest, List.copyOf(keywords), List.copyOf(versions));
    }

    private static VersionItem parseVersion(JsonObject obj, URI baseUri, String scriptId,
                                            Consumer<String> warn) {
        String version = stringOr(obj, "version", "");
        if (version.isEmpty()) {
            return null;
        }
        String downloadUrl = resolveHttpUrl(baseUri, stringOr(obj, "downloadUrl", ""));
        if (downloadUrl.isEmpty()) {
            warn(warn, "skipping version '" + version + "' of '" + scriptId + "' with missing downloadUrl");
            return null;
        }
        String sha256 = normalizeSha256(stringOr(obj, "sha256", ""));
        if (!sha256.isEmpty() && !SHA256_HEX.matcher(sha256).matches()) {
            warn(warn, "skipping version '" + version + "' of '" + scriptId + "' with invalid sha256");
            return null;
        }
        String releasedAt = stringOr(obj, "releasedAt", "");
        String changelog = stringOr(obj, "changelog", "");
        String minModVersion = stringOr(obj, "minModVersion", "");
        List<String> mcVersions = stringList(obj.get("mcVersions"), false);
        List<String> permissions = stringList(obj.get("permissions"), true);
        long size = Math.max(0L, longOr(obj, "size", 0L));

        Map<String, String> dependencies = parseDependencyMap(obj.get("dependencies"), warn);
        Map<String, String> services = parseDependencyMap(obj.get("services"), warn);

        List<PreviewFile> previews = new ArrayList<>();
        JsonElement prevEl = obj.get("previewFiles");
        if (prevEl != null && prevEl.isJsonArray()) {
            for (JsonElement p : prevEl.getAsJsonArray()) {
                if (p.isJsonObject()) {
                    JsonObject po = p.getAsJsonObject();
                    String path = stringOr(po, "path", "");
                    String url = resolveHttpUrl(baseUri, stringOr(po, "url", ""));
                    if (!path.isEmpty() && !url.isEmpty()) {
                        previews.add(new PreviewFile(path, url));
                    }
                }
            }
        }
        return new VersionItem(version, releasedAt, changelog, minModVersion,
                mcVersions, permissions, downloadUrl, sha256, size, List.copyOf(previews), dependencies, services);
    }

    /** Strips optional {@code sha256:} prefix and lowercases. */
    public static String normalizeSha256(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("sha256:")) {
            s = s.substring("sha256:".length()).trim();
        }
        return s;
    }

    /** Resolves a relative URL against {@code baseUri}; allows only http/https. */
    public static String resolveHttpUrl(URI baseUri, String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            URI uri = baseUri != null ? baseUri.resolve(trimmed) : URI.create(trimmed);
            String scheme = uri.getScheme();
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                return uri.toString();
            }
            return "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** Resolves an endpoint template containing `{var}` placeholders against {@code baseUri}. */
    private static String resolveTemplateUrl(URI baseUri, String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (baseUri == null) {
            return "";
        }
        // Temporarily replace `{...}` placeholders so URI.resolve handles relative templates.
        String safe = trimmed.replace("{", "__NM_OPEN__").replace("}", "__NM_CLOSE__");
        String resolved = resolveHttpUrl(baseUri, safe);
        return resolved.replace("__NM_OPEN__", "{").replace("__NM_CLOSE__", "}");
    }

    private static URI safeBaseUri(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            return null;
        }
        try {
            return URI.create(sourceUrl.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String stringOr(JsonObject obj, String key, String fallback) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return fallback;
        }
        String s = el.getAsString().trim();
        return s.isEmpty() ? fallback : s;
    }

    private static String nullableString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return null;
        }
        return el.getAsString();
    }

    private static int intOr(JsonObject obj, String key, int fallback) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return fallback;
        }
        try {
            return el.getAsInt();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static long longOr(JsonObject obj, String key, long fallback) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return fallback;
        }
        try {
            return el.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static Double doubleOrNull(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return null;
        }
        try {
            return el.getAsDouble();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<String> stringList(JsonElement el, boolean lowercase) {
        if (el == null || !el.isJsonArray()) {
            return List.of();
        }
        JsonArray arr = el.getAsJsonArray();
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonPrimitive()) {
                continue;
            }
            String s = item.getAsString().trim();
            if (lowercase) {
                s = s.toLowerCase(Locale.ROOT);
            }
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return List.copyOf(out);
    }

    private static void warn(Consumer<String> sink, String message) {
        if (sink != null) {
            sink.accept(message);
        }
    }
}
