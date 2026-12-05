package ink.tuanzi.neomacros.adapter.mixin;

import ink.tuanzi.neomacros.adapter.FabricInputPort;
import net.minecraft.client.resources.language.ClientLanguage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Shows package key bindings under their own name in the controls menu. A
 * mapping's display text is the translation of its mapping name, and
 * {@code neomacros.key.<package_id>.<name>} has no lang entry (it is chosen
 * by the package at run time). The lookup answers with the label the
 * package gave the binding, else the binding id; every other key keeps the
 * vanilla translation.
 */
@Mixin(ClientLanguage.class)
public abstract class KeybindLabelMixin {

    @Inject(method = "getOrDefault(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            at = @At("HEAD"), cancellable = true)
    private void neomacros$keybindLabel(String key, String fallback,
                                        CallbackInfoReturnable<String> cir) {
        String label = FabricInputPort.displayLabel(key);
        if (label != null) {
            cir.setReturnValue(label);
        }
    }
}
