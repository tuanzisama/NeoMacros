package ink.tuanzi.neomacros.fabric.marketplace;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ink.tuanzi.neomacros.core.marketplace.TarGzPackageExtractor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Owns {@code config/NeoMacros/marketplace-installed.json}: provenance and
 * per-file SHA-256 baseline for every script installed through the Marketplace
 * (keyed by canonical {@code package_id}). Enables exact update detection and
 * local-modification protection before overwriting a user-edited script.
 */
public final class InstalledScriptStore {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Persisted provenance record for one marketplace-installed macro. */
    public record InstalledRecord(
            String packageId,
            String name,
            String category,
            String sourceId,
            String sourceUrl,
            String installedVersion,
            long installedAt,
            long updatedAt,
            String archiveSha256,
            Map<String, String> fileHashes,
            String directUrl) {
    }

    private final Path file;
    private final Consumer<String> warn;
    private final Map<String, InstalledRecord> records = new LinkedHashMap<>();

    public InstalledScriptStore(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn != null ? warn : m -> { };
        load();
    }

    public synchronized List<InstalledRecord> all() {
        return List.copyOf(records.values());
    }

    public synchronized InstalledRecord get(String packageId) {
        return packageId == null ? null : records.get(packageId);
    }

    public synchronized void put(InstalledRecord record) {
        records.put(record.packageId(), record);
        save();
    }

    public synchronized boolean remove(String packageId) {
        if (packageId == null || records.remove(packageId) == null) {
            return false;
        }
        save();
        return true;
    }

    /** Keeps category in sync when a user moves an installed macro across categories. */
    public synchronized void updateCategory(String packageId, String newCategory) {
        InstalledRecord existing = records.get(packageId);
        if (existing == null || existing.category().equals(newCategory)) {
            return;
        }
        records.put(packageId, new InstalledRecord(
                existing.packageId(), existing.name(), newCategory,
                existing.sourceId(), existing.sourceUrl(), existing.installedVersion(),
                existing.installedAt(), existing.updatedAt(), existing.archiveSha256(),
                existing.fileHashes(), existing.directUrl()));
        save();
    }

    /**
     * Compares files currently on disk in {@code macroFolder} against the
     * recorded {@code fileHashes}. Returns a sorted list of relative POSIX
     * paths that were modified, added, or deleted locally; empty when clean.
     */
    public static List<String> detectLocalModifications(InstalledRecord record, Path macroFolder) {
        if (record == null || record.fileHashes() == null || record.fileHashes().isEmpty()) {
            return List.of();
        }
        if (macroFolder == null || !Files.isDirectory(macroFolder)) {
            return List.of();
        }
        Map<String, String> current = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(macroFolder)) {
            walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).forEach(p -> {
                String rel = macroFolder.relativize(p).toString().replace('\\', '/');
                try {
                    current.put(rel, TarGzPackageExtractor.sha256Hex(Files.readAllBytes(p)));
                } catch (IOException e) {
                    current.put(rel, "<unreadable>");
                }
            });
        } catch (IOException e) {
            return List.of();
        }
        TreeSet<String> diffs = new TreeSet<>();
        for (Map.Entry<String, String> expected : record.fileHashes().entrySet()) {
            String actualHash = current.get(expected.getKey());
            if (actualHash == null || !actualHash.equals(expected.getValue())) {
                diffs.add(expected.getKey());
            }
        }
        for (String actualPath : current.keySet()) {
            if (!record.fileHashes().containsKey(actualPath)) {
                diffs.add(actualPath);
            }
        }
        return diffs.isEmpty() ? List.of() : List.copyOf(diffs);
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn.accept("cannot read " + file.getFileName() + ": " + e.getMessage());
            return;
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(content).getAsJsonObject();
        } catch (RuntimeException e) {
            quarantine(e);
            return;
        }
        JsonElement itemsEl = root.get("installed");
        if (itemsEl == null || !itemsEl.isJsonArray()) {
            quarantine(new IllegalStateException("'installed' is not an array"));
            return;
        }
        for (JsonElement el : itemsEl.getAsJsonArray()) {
            try {
                JsonObject obj = el.getAsJsonObject();
                String packageId = obj.get("packageId").getAsString();
                String name = obj.get("name").getAsString();
                String category = obj.get("category").getAsString();
                String sourceId = obj.get("sourceId").getAsString();
                String sourceUrl = obj.has("sourceUrl") && !obj.get("sourceUrl").isJsonNull()
                        ? obj.get("sourceUrl").getAsString() : "";
                String version = obj.get("installedVersion").getAsString();
                long installedAt = obj.has("installedAt") ? obj.get("installedAt").getAsLong() : 0L;
                long updatedAt = obj.has("updatedAt") ? obj.get("updatedAt").getAsLong() : installedAt;
                String archiveSha = obj.has("archiveSha256") && !obj.get("archiveSha256").isJsonNull()
                        ? obj.get("archiveSha256").getAsString() : "";
                String directUrl = obj.has("directUrl") && !obj.get("directUrl").isJsonNull()
                        ? obj.get("directUrl").getAsString() : null;
                Map<String, String> hashes = new LinkedHashMap<>();
                if (obj.has("fileHashes") && obj.get("fileHashes").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> entry : obj.getAsJsonObject("fileHashes").entrySet()) {
                        if (entry.getValue().isJsonPrimitive()) {
                            hashes.put(entry.getKey(), entry.getValue().getAsString());
                        }
                    }
                }
                records.put(packageId, new InstalledRecord(
                        packageId, name, category, sourceId, sourceUrl, version,
                        installedAt, updatedAt, archiveSha,
                        Collections.unmodifiableMap(hashes), directUrl));
            } catch (RuntimeException e) {
                warn.accept("skipping malformed installed script record: " + e.getMessage());
            }
        }
    }

    private synchronized void save() {
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        JsonArray arr = new JsonArray();
        List<InstalledRecord> sorted = new ArrayList<>(records.values());
        sorted.sort((a, b) -> a.packageId().compareTo(b.packageId()));
        for (InstalledRecord r : sorted) {
            JsonObject obj = new JsonObject();
            obj.addProperty("packageId", r.packageId());
            obj.addProperty("name", r.name());
            obj.addProperty("category", r.category());
            obj.addProperty("sourceId", r.sourceId());
            obj.addProperty("sourceUrl", r.sourceUrl());
            obj.addProperty("installedVersion", r.installedVersion());
            obj.addProperty("installedAt", r.installedAt());
            obj.addProperty("updatedAt", r.updatedAt());
            obj.addProperty("archiveSha256", r.archiveSha256());
            if (r.directUrl() != null) {
                obj.addProperty("directUrl", r.directUrl());
            }
            JsonObject hashes = new JsonObject();
            r.fileHashes().forEach(hashes::addProperty);
            obj.add("fileHashes", hashes);
            arr.add(obj);
        }
        root.add("installed", arr);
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
        warn.accept(file.getFileName() + " is corrupt (" + cause.getMessage() + "); starting empty");
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".corrupted"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            warn.accept("cannot quarantine corrupt installed file: " + e.getMessage());
        }
    }
}
