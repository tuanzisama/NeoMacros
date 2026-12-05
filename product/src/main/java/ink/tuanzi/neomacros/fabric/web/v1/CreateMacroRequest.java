package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

/**
 * The package scaffold request: the author slug and package name (both
 * {@code [a-z0-9_]{1,64}}, composing {@code package_id = author.name}), an
 * optional description for the generated manifest, and the load timing.
 */
public record CreateMacroRequest(
        @NmDesc("The author slug ([a-z0-9_], 1-64 chars)") String author,
        @NmDesc("The package name ([a-z0-9_], 1-64 chars); the composed package_id author.name must be unique")
        String name,
        @NmDesc("Optional description for the generated manifest") @NmNullable String description,
        @NmDesc("The load timing of the package: always, world, or manual (defaults to world)")
        @NmNullable String lifecycle) {
}
