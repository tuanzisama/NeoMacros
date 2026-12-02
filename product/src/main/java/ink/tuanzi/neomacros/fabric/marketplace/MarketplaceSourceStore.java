package ink.tuanzi.neomacros.fabric.marketplace;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ink.tuanzi.neomacros.core.module.manifest.PackageIdMigrator;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Owns {@code config/NeoMacros/marketplace-sources.json}: configured
 * marketplace registries (built-in official source plus arbitrary user-added
 * public or private sources). Follows the {@code DeviceRegistry} persistence
 * idiom: atomic {@code .bak} backup on write and {@code .corrupted} quarantine
 * on parse failure. Custom HTTP headers for private sources persist here and
 * are never echoed back in API responses.
 */
public final class MarketplaceSourceStore {

    public static final String BUILTIN_OFFICIAL_ID = "official";
    public static final String BUILTIN_OFFICIAL_NAME = "NeoMacros Official";
    public static final String BUILTIN_OFFICIAL_URL = "https://neomacros.tuanzi.ink/marketplace/index.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** One persisted marketplace source configuration. */
    public record SourceRecord(
            String id,
            String name,
            String url,
            boolean enabled,
            boolean builtin,
            int priority,
            Map<String, String> headers,
            long addedAt) {

        /** Header keys only (safe for API responses; secret values stay on disk). */
        public List<String> headerNames() {
            return headers == null || headers.isEmpty() ? List.of() : List.copyOf(headers.keySet());
        }
    }

    private final Path file;
    private final Consumer<String> warn;
    private final Map<String, SourceRecord> sources = new LinkedHashMap<>();

    public MarketplaceSourceStore(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn != null ? warn : m -> { };
        loadOrSeed();
    }

    /** All configured sources ordered by (priority ASC, addedAt ASC). */
    public synchronized List<SourceRecord> all() {
        return sources.values().stream()
                .sorted(Comparator.comparingInt(SourceRecord::priority)
                        .thenComparingLong(SourceRecord::addedAt)
                        .thenComparing(SourceRecord::id))
                .toList();
    }

    /** Enabled sources in priority order. */
    public synchronized List<SourceRecord> enabledSources() {
        return all().stream().filter(SourceRecord::enabled).toList();
    }

    /** Looks up one source by id, or null. */
    public synchronized SourceRecord get(String id) {
        return id == null ? null : sources.get(id);
    }

    /** Adds a new custom source and persists. */
    public synchronized SourceRecord add(String name, String url, boolean enabled,
                                         Integer priority, Map<String, String> headers) {
        String cleanUrl = url.trim();
        for (SourceRecord existing : sources.values()) {
            if (existing.url().equalsIgnoreCase(cleanUrl)) {
                throw new IllegalStateException("source URL already configured: " + cleanUrl);
            }
        }
        String displayName = (name == null || name.isBlank()) ? defaultNameFromUrl(cleanUrl) : name.trim();
        String id = allocateId(displayName);
        int nextPriority = priority != null ? priority : nextPriority();
        Map<String, String> cleanHeaders = sanitizeHeaders(headers);
        SourceRecord created = new SourceRecord(
                id, displayName, cleanUrl, enabled, false, nextPriority,
                cleanHeaders, System.currentTimeMillis());
        sources.put(id, created);
        save();
        return created;
    }

    /**
     * Updates selected fields of an existing source. Passing {@code null} for
     * {@code headers} preserves existing headers; passing a map merges/overwrites
     * those keys; {@code removeHeaders} deletes named header keys first.
     */
    public synchronized SourceRecord update(String id, String name, String url,
                                            Boolean enabled, Integer priority,
                                            Map<String, String> headers, List<String> removeHeaders) {
        SourceRecord existing = sources.get(id);
        if (existing == null) {
            return null;
        }
        String nextName = (name != null && !name.isBlank()) ? name.trim() : existing.name();
        String nextUrl = (url != null && !url.isBlank()) ? url.trim() : existing.url();
        if (!nextUrl.equalsIgnoreCase(existing.url())) {
            for (SourceRecord other : sources.values()) {
                if (!other.id().equals(id) && other.url().equalsIgnoreCase(nextUrl)) {
                    throw new IllegalStateException("source URL already configured: " + nextUrl);
                }
            }
        }
        boolean nextEnabled = enabled != null ? enabled : existing.enabled();
        int nextPriority = priority != null ? priority : existing.priority();

        Map<String, String> nextHeaders = new LinkedHashMap<>(existing.headers());
        if (removeHeaders != null) {
            for (String key : removeHeaders) {
                if (key != null) {
                    nextHeaders.remove(key.trim());
                }
            }
        }
        if (headers != null) {
            nextHeaders.putAll(sanitizeHeaders(headers));
        }

        SourceRecord updated = new SourceRecord(
                existing.id(), nextName, nextUrl, nextEnabled, existing.builtin(),
                nextPriority, Map.copyOf(nextHeaders), existing.addedAt());
        sources.put(id, updated);
        save();
        return updated;
    }

    /** Removes a custom source; returns false when unknown, throws on built-in sources. */
    public synchronized boolean remove(String id) {
        SourceRecord existing = sources.get(id);
        if (existing == null) {
            return false;
        }
        if (existing.builtin()) {
            throw new SecurityException("built-in source '" + id + "' cannot be deleted (disable it instead)");
        }
        sources.remove(id);
        save();
        return true;
    }

    /**
     * Validates a marketplace index or download URL against the configured
     * HTTP policy. {@code https://} and loopback {@code http://} are always
     * allowed; non-loopback {@code http://} requires {@code allowHttp = true}.
     */
    public static URI validateHttpUrl(String rawUrl, boolean allowHttp) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL must not be empty");
        }
        String trimmed = rawUrl.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i)) || trimmed.charAt(i) < 0x20) {
                throw new IllegalArgumentException("URL contains illegal whitespace or control characters");
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("malformed URL: " + e.getMessage(), e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL must include a host");
        }
        if ("https".equals(scheme)) {
            return uri;
        }
        if ("http".equals(scheme)) {
            if (allowHttp || isLoopbackHost(host)) {
                return uri;
            }
            throw new IllegalArgumentException(
                    "plain http:// sources are disabled (use https://, loopback, or enable core.marketplace.allowHttpSources)");
        }
        throw new IllegalArgumentException("unsupported URL scheme '" + scheme + "' (only https/http allowed)");
    }

    /** Returns whether two URLs share the exact same {@code (scheme, host, port)} origin. */
    public static boolean sameOrigin(String urlA, String urlB) {
        try {
            URI a = URI.create(urlA);
            URI b = URI.create(urlB);
            String schemeA = a.getScheme() == null ? "" : a.getScheme().toLowerCase(Locale.ROOT);
            String schemeB = b.getScheme() == null ? "" : b.getScheme().toLowerCase(Locale.ROOT);
            if (!schemeA.equals(schemeB) || schemeA.isEmpty()) {
                return false;
            }
            String hostA = a.getHost() == null ? "" : a.getHost().toLowerCase(Locale.ROOT);
            String hostB = b.getHost() == null ? "" : b.getHost().toLowerCase(Locale.ROOT);
            if (!hostA.equals(hostB) || hostA.isEmpty()) {
                return false;
            }
            return effectivePort(a, schemeA) == effectivePort(b, schemeB);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri, String scheme) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equals(scheme) ? 443 : 80;
    }

    private static boolean isLoopbackHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h)) {
            return true;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static Map<String, String> sanitizeHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String k = entry.getKey().trim();
            String v = entry.getValue().trim();
            if (k.isEmpty() || v.isEmpty()) {
                continue;
            }
            if (containsCrLf(k) || containsCrLf(v)) {
                throw new IllegalArgumentException("header contains illegal CR/LF characters");
            }
            String lower = k.toLowerCase(Locale.ROOT);
            if ("host".equals(lower) || "content-length".equals(lower) || "connection".equals(lower)) {
                throw new IllegalArgumentException("restricted HTTP header not allowed: " + k);
            }
            out.put(k, v);
        }
        return Map.copyOf(out);
    }

    private static boolean containsCrLf(String s) {
        return s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0;
    }

    private int nextPriority() {
        return sources.values().stream().mapToInt(SourceRecord::priority).max().orElse(-1) + 10;
    }

    private String allocateId(String name) {
        String base = PackageIdMigrator.slug(name);
        if (base.length() > 24) {
            base = base.substring(0, 24);
        }
        if (!sources.containsKey(base)) {
            return base;
        }
        for (int i = 2; i <= 99; i++) {
            String candidate = base + "_" + i;
            if (!sources.containsKey(candidate)) {
                return candidate;
            }
        }
        byte[] raw = new byte[4];
        RANDOM.nextBytes(raw);
        return "src_" + HexFormat.of().formatHex(raw);
    }

    private static String defaultNameFromUrl(String url) {
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null ? uri.getHost() : "Custom Source";
        } catch (IllegalArgumentException e) {
            return "Custom Source";
        }
    }

    private void loadOrSeed() {
        if (!Files.exists(file)) {
            seedDefaultOfficial();
            save();
            return;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn.accept("cannot read " + file.getFileName() + ": " + e.getMessage());
            seedDefaultOfficial();
            return;
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(content).getAsJsonObject();
        } catch (RuntimeException e) {
            quarantine(e);
            seedDefaultOfficial();
            save();
            return;
        }
        JsonElement arrEl = root.get("sources");
        if (arrEl == null || !arrEl.isJsonArray()) {
            quarantine(new IllegalStateException("'sources' is not an array"));
            seedDefaultOfficial();
            save();
            return;
        }
        for (JsonElement element : arrEl.getAsJsonArray()) {
            try {
                JsonObject obj = element.getAsJsonObject();
                String id = obj.get("id").getAsString();
                String name = obj.get("name").getAsString();
                String url = obj.get("url").getAsString();
                boolean enabled = !obj.has("enabled") || obj.get("enabled").getAsBoolean();
                boolean builtin = obj.has("builtin") && obj.get("builtin").getAsBoolean();
                int priority = obj.has("priority") ? obj.get("priority").getAsInt() : 0;
                long addedAt = obj.has("addedAt") ? obj.get("addedAt").getAsLong() : 0L;
                Map<String, String> headers = new LinkedHashMap<>();
                if (obj.has("headers") && obj.get("headers").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> h : obj.getAsJsonObject("headers").entrySet()) {
                        if (h.getValue().isJsonPrimitive()) {
                            headers.put(h.getKey(), h.getValue().getAsString());
                        }
                    }
                }
                sources.put(id, new SourceRecord(id, name, url, enabled, builtin, priority,
                        Map.copyOf(headers), addedAt));
            } catch (RuntimeException e) {
                warn.accept("skipping malformed marketplace source entry: " + e.getMessage());
            }
        }
        if (sources.isEmpty()) {
            seedDefaultOfficial();
            save();
        }
    }

    private void seedDefaultOfficial() {
        sources.put(BUILTIN_OFFICIAL_ID, new SourceRecord(
                BUILTIN_OFFICIAL_ID, BUILTIN_OFFICIAL_NAME, BUILTIN_OFFICIAL_URL,
                true, true, 0, Map.of(), System.currentTimeMillis()));
    }

    private synchronized void save() {
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        JsonArray arr = new JsonArray();
        for (SourceRecord source : all()) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", source.id());
            obj.addProperty("name", source.name());
            obj.addProperty("url", source.url());
            obj.addProperty("enabled", source.enabled());
            obj.addProperty("builtin", source.builtin());
            obj.addProperty("priority", source.priority());
            obj.addProperty("addedAt", source.addedAt());
            if (!source.headers().isEmpty()) {
                JsonObject h = new JsonObject();
                source.headers().forEach(h::addProperty);
                obj.add("headers", h);
            }
            arr.add(obj);
        }
        root.add("sources", arr);
        try {
            Files.createDirectories(file.getParent());
            if (Files.exists(file)) {
                Files.copy(file, file.resolveSibling(file.getFileName() + ".bak"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(file, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn.accept("cannot write " + file.getFileName() + ": " + e.getMessage());
        }
    }

    private void quarantine(Exception cause) {
        warn.accept(file.getFileName() + " is corrupt (" + cause.getMessage() + "); resetting defaults");
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".corrupted"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            warn.accept("cannot quarantine corrupt sources file: " + e.getMessage());
        }
    }
}
