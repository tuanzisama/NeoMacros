package ink.tuanzi.neomacros.core.module.manifest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Flattens the legacy two-level macros layout ({@code
 * macros/<category>/<package_id>/}) into the flat {@code
 * macros/<package_id>/} layout on first discovery: each package folder is
 * moved to the macros root and emptied category directories are removed.
 * The manifest is not touched — what a package does is no longer declared
 * there.
 *
 * <p>Conflicts (a package folder already present at the root) are skipped
 * with a warning; nothing is ever overwritten or deleted. Safe to call
 * repeatedly: without legacy category directories it is a no-op, so it can
 * run on every discovery pass.
 */
public final class CategoryFolderMigrator {

    /** Directory names of the pre-flatten two-level layout. */
    private static final List<String> LEGACY_CATEGORY_DIRS = List.of("keypress", "event", "services");

    private CategoryFolderMigrator() {
    }

    /**
     * Moves every package folder still living under a legacy category
     * directory to the macros root. {@code warn} receives one line per
     * skipped conflict and per completed move.
     */
    public static void flattenIfNeeded(Path macrosRoot, Consumer<String> warn) {
        for (String category : LEGACY_CATEGORY_DIRS) {
            Path categoryDir = macrosRoot.resolve(category);
            if (Files.isDirectory(categoryDir)) {
                flattenCategoryDir(macrosRoot, categoryDir, category, warn);
            }
        }
    }

    /** Whether {@code folderName} is one of the legacy category directory names. */
    public static boolean isLegacyCategoryDir(String folderName) {
        return LEGACY_CATEGORY_DIRS.contains(folderName);
    }

    private static void flattenCategoryDir(Path macrosRoot, Path categoryDir,
                                           String category, Consumer<String> warn) {
        List<Path> folders;
        try (Stream<Path> files = Files.list(categoryDir)) {
            folders = files.filter(Files::isDirectory)
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            warn.accept("cannot flatten legacy '" + category + "' folder: " + e.getMessage());
            return;
        }
        boolean allMoved = true;
        for (Path folder : folders) {
            String name = folder.getFileName().toString();
            Path target = macrosRoot.resolve(name);
            if (Files.exists(target)) {
                warn.accept("cannot flatten legacy '" + category + "/" + name
                        + "': '" + name + "' already exists at the macros root (resolve the"
                        + " duplicate manually; nothing was overwritten)");
                allMoved = false;
                continue;
            }
            try {
                Files.move(folder, target);
            } catch (IOException e) {
                warn.accept("cannot move legacy '" + category + "/" + name
                        + "' to the macros root: " + e.getMessage());
                allMoved = false;
                continue;
            }
            warn.accept("flattened legacy script folder '" + category + "/" + name
                    + "' -> '" + name + "'");
        }
        if (allMoved) {
            try {
                Files.delete(categoryDir);
            } catch (IOException e) {
                warn.accept("legacy '" + category + "' folder is empty but could"
                        + " not be removed: " + e.getMessage());
            }
        } else if (!folders.isEmpty()) {
            warn.accept("legacy '" + category + "' folder kept: it still contains"
                    + " unresolved scripts");
        }
    }
}
