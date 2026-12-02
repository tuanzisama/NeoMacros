package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

/**
 * The macro scaffold request: a category directory, the author slug and macro
 * name (both {@code [a-z0-9_]{1,64}}, composing {@code package_id = author.name}),
 * and an optional description for the generated manifest.
 */
public record CreateMacroRequest(
        @NmDesc("The category directory: keypress, event, or services") String category,
        @NmDesc("The author slug ([a-z0-9_], 1-64 chars)") String author,
        @NmDesc("The macro name ([a-z0-9_], 1-64 chars, unique across categories)") String name,
        @NmDesc("Optional description for the generated manifest") @NmNullable String description) {
}
