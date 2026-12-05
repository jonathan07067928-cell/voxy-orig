package dev.voxy;

import dev.voxy.feature.CrystalFeature;
import dev.voxy.feature.VoxyFeature;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;

import java.util.List;

public final class Voxy implements ClientModInitializer {
    public static final String MOD_ID = "voxy";

    /** Add future features here. Each one is self-contained. */
    private static final List<VoxyFeature> FEATURES = List.of(
            new CrystalFeature()
    );

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft mc) {
        for (VoxyFeature feature : FEATURES) {
            feature.tick(mc);
        }
    }
}
