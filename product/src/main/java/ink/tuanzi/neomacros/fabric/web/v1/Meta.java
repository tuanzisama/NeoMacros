package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;

import java.util.List;

/**
 * The unsigned version-negotiation probe the panel sends first. Contains no
 * sensitive data; hardening (Host, CORS) still applies.
 *
 * @param api         the supported API major versions
 * @param contract    the panel contract generation; {@code 2} is the package
 *                    model (NeoMacros 0.9.0) — an editor that only speaks an
 *                    older contract stops here instead of misreading the panel
 * @param modVersion  the mod version
 * @param gameVersion the running Minecraft version
 * @param channel     the build channel: release, dev, canary or local
 */
public record Meta(
        @NmDesc("Supported API major versions") List<Integer> api,
        @NmDesc("The panel contract generation; 2 is the package model of NeoMacros 0.9.0")
        int contract,
        @NmDesc("The mod version") String modVersion,
        @NmDesc("The running Minecraft version") String gameVersion,
        @NmDesc("The build channel: release, dev, canary or local") String channel) {

    /** The contract generation this build speaks. */
    public static final int CONTRACT = 2;
}
