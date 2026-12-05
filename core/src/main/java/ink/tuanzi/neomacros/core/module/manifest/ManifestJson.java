package ink.tuanzi.neomacros.core.module.manifest;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Locale;

/** Writes a {@link MacroManifest} as the host and the editor save it. */
final class ManifestJson {

    private ManifestJson() {
    }

    /**
     * Strict JSON with a 2-space indent, keys in {@link MacroManifest#FIELD_ORDER}
     * order, optional fields left out when empty, and {@code lifecycle}
     * always spelled out. The text ends with a newline.
     */
    static String write(MacroManifest manifest) {
        JsonObject root = new JsonObject();
        root.addProperty("package_id", manifest.packageId());
        root.addProperty("name", manifest.name());
        root.addProperty("version", manifest.version());
        root.addProperty("author", manifest.author());
        addIfPresent(root, "description", manifest.description());
        addIfPresent(root, "license", manifest.license());
        addIfPresent(root, "homepage", manifest.homepage());
        addIfPresent(root, "supportURL", manifest.supportURL());
        addIfPresent(root, "main", manifest.main());
        if (!manifest.exportsOrEmpty().isEmpty()) {
            JsonObject exports = new JsonObject();
            sortedKeys(manifest.exportsOrEmpty()).forEach(key ->
                    exports.addProperty(key, manifest.exportsOrEmpty().get(key)));
            root.add("exports", exports);
        }
        root.addProperty("lifecycle",
                manifest.lifecycleOrDefault().name().toLowerCase(Locale.ROOT));
        addDependencies(root, "dependencies", manifest.dependencies());
        addDependencies(root, "services", manifest.services());
        MacroManifest.Engines engines = manifest.enginesOrEmpty();
        if (!engines.neomacros().isEmpty() || !engines.minecraft().isEmpty()) {
            JsonObject engine = new JsonObject();
            if (!engines.neomacros().isEmpty()) {
                engine.addProperty("neomacros", engines.neomacros());
            }
            if (engines.minecraft().size() == 1) {
                engine.addProperty("minecraft", engines.minecraft().get(0));
            } else if (!engines.minecraft().isEmpty()) {
                engine.add("minecraft", strings(engines.minecraft()));
            }
            root.add("engines", engine);
        }
        if (!manifest.permissions().isEmpty()) {
            root.add("permissions", strings(manifest.permissions()));
        }
        if (!manifest.keywords().isEmpty()) {
            root.add("keywords", strings(manifest.keywords()));
        }
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
                .toJson(root) + "\n";
    }

    private static void addIfPresent(JsonObject root, String key, String value) {
        if (value != null && !value.isEmpty()) {
            root.addProperty(key, value);
        }
    }

    /** The npm mapping: a bare range, or {@code {version, url}} when a source is named. */
    private static void addDependencies(JsonObject root, String key,
                                         java.util.Map<String, MacroManifest.Dependency> dependencies) {
        if (dependencies.isEmpty()) {
            return;
        }
        JsonObject block = new JsonObject();
        for (String id : sortedKeys(dependencies)) {
            MacroManifest.Dependency dependency = dependencies.get(id);
            if (dependency.url().isEmpty()) {
                block.addProperty(id, dependency.range());
            } else {
                JsonObject entry = new JsonObject();
                entry.addProperty("version", dependency.range());
                entry.addProperty("url", dependency.url());
                block.add(id, entry);
            }
        }
        root.add(key, block);
    }

    /**
     * The keys in their written order: the main entry ({@code "."}) first,
     * everything else lexicographically. The written text must depend only
     * on the content — an in-memory map's iteration order must not reach
     * the file.
     */
    private static java.util.List<String> sortedKeys(java.util.Map<String, ?> map) {
        java.util.List<String> keys = new java.util.ArrayList<>(map.keySet());
        keys.sort((a, b) -> {
            if (a.equals(".")) {
                return b.equals(".") ? 0 : -1;
            }
            if (b.equals(".")) {
                return 1;
            }
            return a.compareTo(b);
        });
        return keys;
    }

    private static JsonArray strings(Iterable<String> values) {
        JsonArray array = new JsonArray();
        values.forEach(array::add);
        return array;
    }
}
