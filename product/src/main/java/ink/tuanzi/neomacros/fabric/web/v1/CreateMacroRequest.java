package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

/**
 * The macro scaffold request: a script type, the author slug and macro name
 * (both {@code [a-z0-9_]{1,64}}, composing {@code package_id = author.name}),
 * and an optional description for the generated manifest.
 */
public record CreateMacroRequest(
        @NmDesc("The script type: keypress, event, or services") String category,
        @NmDesc("The author slug ([a-z0-9_], 1-64 chars)") String author,
        @NmDesc("The macro name ([a-z0-9_], 1-64 chars); the composed package_id author.name must be unique") String name,
        @NmDesc("Optional description for the generated manifest") @NmNullable String description) {
}
