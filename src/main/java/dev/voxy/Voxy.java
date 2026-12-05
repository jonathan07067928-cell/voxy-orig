package dev.voxy;

import dev.voxy.feature.AnchorFeature;
import dev.voxy.feature.CrystalFeature;
import dev.voxy.feature.HoverTotemFeature;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;

public final class Voxy implements ClientModInitializer {
    public static final String MOD_ID = "voxy";

    private final CrystalFeature crystal = new CrystalFeature();
    private final AnchorFeature anchor = new AnchorFeature();
    private final HoverTotemFeature hoverTotem = new HoverTotemFeature();

    @Override
    public void onInitializeClient() {
        crystal.register();
        anchor.register();
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft mc) {
        hoverTotem.tick(mc); // only does anything while your inventory screen is open
        anchor.tick(mc);
        // Crystal never runs while an Anchor sequence is in progress.
        if (!anchor.isBusy()) {
            crystal.tick(mc);
        }
    }
}
