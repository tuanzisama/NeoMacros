package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;

import java.util.List;

/**
 * The outcome of an applied migration: the package as it is now, where the
 * originals were backed up to, and the plan's notes (the side effects the
 * confirmation listed).
 *
 * @param macro     the migrated package (its {@code compat} is {@code ok}
 *                  when the write and the re-parse both succeeded)
 * @param backupDir the absolute folder holding the pre-migration files
 * @param notes     what was done and what the author should look at
 */
public record MigrationResult(
        MacroView macro,
        @NmDesc("The absolute folder the pre-migration files were backed up to")
        String backupDir,
        List<String> notes) {
}
