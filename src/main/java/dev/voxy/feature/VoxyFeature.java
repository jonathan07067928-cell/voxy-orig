package dev.voxy.feature;

import net.minecraft.client.Minecraft;

public interface VoxyFeature {
    /** Called once per client tick (after vanilla input handling). */
    void tick(Minecraft mc);
}
