package dev.voxy;

import dev.voxy.feature.AnchorFeature;
import dev.voxy.feature.CrystalFeature;
import dev.voxy.feature.HoverTotemFeature;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Method;

public final class Voxy implements ClientModInitializer {
    public static final String MOD_ID = "voxy";

    /** Master switch, toggled silently with NumLock. Every module checks this. */
    private static volatile boolean enabled = true;

    public static boolean isEnabled() {
        return enabled;
    }

    private final CrystalFeature crystal = new CrystalFeature();
    private final AnchorFeature anchor = new AnchorFeature();
    private final HoverTotemFeature hoverTotem = new HoverTotemFeature();

    private boolean numLockWasDown = false;

    @Override
    public void onInitializeClient() {
        crystal.register();
        anchor.register();
        // Crystal runs BEFORE vanilla handles your right-click each tick, so vanilla and the
        // mod never both click in the same tick.
        ClientTickEvents.START_CLIENT_TICK.register(this::onStartTick);
        // Anchor and Hover Totem keep running after vanilla's input handling.
        ClientTickEvents.END_CLIENT_TICK.register(this::onEndTick);
    }

    private void onStartTick(Minecraft mc) {
        pollToggle(mc);
        if (!enabled) return; // everything is stopped while disabled

        // Crystal never runs while an Anchor sequence is in progress.
        if (!anchor.isBusy()) {
            crystal.tick(mc);
        }
    }

    private void onEndTick(Minecraft mc) {
        pollToggle(mc);
        if (!enabled) return;

        hoverTotem.tick(mc); // only does anything while your inventory screen is open
        anchor.tick(mc);
    }

    /** NumLock press (not hold) flips the master switch. No messages of any kind. */
    private void pollToggle(Minecraft mc) {
        long window = windowHandle(mc);
        if (window == 0L) return;

        boolean down = GLFW.glfwGetKey(window, GLFW.GLFW_KEY_NUM_LOCK) == GLFW.GLFW_PRESS;
        if (down && !numLockWasDown) {
            enabled = !enabled;
            if (!enabled) {
                crystal.stop(mc);
                anchor.stop();
            }
        }
        numLockWasDown = down;
    }

    private static long windowHandle(Minecraft mc) {
        long current = GLFW.glfwGetCurrentContext();
        if (current != 0L) return current;
        try {
            Object window = mc.getWindow();
            for (String name : new String[] {"handle", "getWindow"}) {
                try {
                    Method m = window.getClass().getMethod(name);
                    if (m.getReturnType() == long.class) return (long) m.invoke(window);
                } catch (NoSuchMethodException ignored) {
                    // try next name
                }
            }
        } catch (ReflectiveOperationException ignored) {
            // fall through
        }
        return 0L;
    }
}
