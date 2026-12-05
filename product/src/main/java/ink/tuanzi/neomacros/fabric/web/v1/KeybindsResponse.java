package ink.tuanzi.neomacros.fabric.web.v1;

import java.util.List;

/** The keybind registry: every remembered key binding, in first-registration order. */
public record KeybindsResponse(List<KeybindingView> keybindings) {
}
