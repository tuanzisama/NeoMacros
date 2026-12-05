package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

import java.util.List;

/**
 * One migration plan: what the mod will write when a package that predates
 * the package model is migrated. Nothing is written until the plan is
 * applied. A plan that cannot be applied carries a {@code reason} and no
 * {@code *After} text; the author fixes the package by hand then.
 *
 * @param id               the package id
 * @param applicable       whether the plan can be applied as it is
 * @param reason           why not, when {@code applicable} is false:
 *                         {@code startup_not_found}, {@code startup_ambiguous},
 *                         or {@code register_unsupported_arguments}
 * @param manifestFileName the manifest file the migration replaces
 *                         ({@code neomacro.yml}, or an old-style
 *                         {@code neomacro.json}); null when the manifest
 *                         already is current
 * @param manifestBefore   the manifest as it is on disk; null with the file name
 * @param manifestAfter    the manifest as it will be written; null when the
 *                         manifest is not rewritten or the plan does not apply
 * @param entryFile        the entry file, relative to the package folder
 * @param entryBefore      the entry source as it is
 * @param entryAfter       the entry source as it will be; null when the plan
 *                         does not apply
 * @param lifecycle        the load timing the package keeps
 * @param deactivateAfter  whether the package ends up switched off (its old
 *                         manifest said {@code autostart: false})
 * @param version          the version the version table receives, so the
 *                         first load is no {@code onInstall}
 * @param notes            what the plan did and what the author should look at
 */
public record MigrationPlan(
        String id,
        boolean applicable,
        @NmNullable String reason,
        @NmDesc("The manifest file the migration replaces; null when the manifest already is current")
        @NmNullable String manifestFileName,
        @NmNullable String manifestBefore,
        @NmNullable String manifestAfter,
        @NmNullable String entryFile,
        @NmNullable String entryBefore,
        @NmNullable String entryAfter,
        MacroLifecycle lifecycle,
        boolean deactivateAfter,
        @NmNullable String version,
        List<String> notes) {
}
