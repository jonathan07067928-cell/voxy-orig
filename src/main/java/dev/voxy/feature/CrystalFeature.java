package dev.voxy.feature;

import dev.voxy.Voxy;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Crystal (ported from the other mod's logic).
 *
 * While right-click is held (and an end crystal was held when it started), every tick:
 *  - break the crystal ONLY if the crosshair is on it,
 *  - place obsidian at the remembered target if it is missing (500 ms cooldown, only when needed),
 *  - place an end crystal ONLY if the crosshair is on the target obsidian and no crystal is there yet.
 * Crystal actions (break / place) are spaced by ACTION_DELAY_TICKS.
 * All actions use the vanilla paths (useItemOn / attack), so the server sees normal packets.
 *
 * Hotbar: the obsidian slot is the REAL selected slot and stays selected until the next tick,
 * so it is drawn on your screen; the next tick switches back to the crystals first.
 */
public final class CrystalFeature implements VoxyFeature {
    private static final double PLACE_RANGE_SQR = 5.0 * 5.0;
    private static final long OBSIDIAN_COOLDOWN_NS = 500_000_000L; // 500 ms
    /** Gap between crystal actions (break / place) in ticks. 1 = 50 ms. Raise to slow down. */
    private static final int ACTION_DELAY_TICKS = 1;

    // ---- state ----
    private boolean armed;
    private int armedSlot = -1;
    private BlockPos targetPos;          // where the obsidian is / should be
    private BlockHitResult supportHit;   // real crosshair hit used to place obsidian there (null for existing obsidian)
    private int tickCounter;
    private int lastActionTick = -100;   // last crystal break or place
    private int lastAttackedId = -1;
    private int lastAttackTick = -100;
    private int placeSeenTicks = 1;      // measured delay between placing a crystal and seeing it (adaptive)
    private int pendingPlaceTick = -1;
    // Not reset on release/target change: the cooldown only measures real obsidian attempts.
    private long lastObsidianNanos = System.nanoTime() - 3_600_000_000_000L;

    // Visible hotbar switch
    private boolean restorePending = false; // obsidian slot is selected, switch back next tick
    private int restoreSlot = -1;

    private boolean internalUse = false; // true while WE call useItemOn

    // Vanilla's private right-click repeat delay (looked up once, by name)
    private static Field rightClickDelayField;
    private static boolean delayLookedUp = false;

    /**
     * Vanilla's own right-click is cancelled when this module is the one acting
     * (between our obsidian placement and the switch back, and on crystals / obsidian while holding
     * End Crystals). Only our own clicks (internalUse) pass. Left-click is never touched.
     */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!Voxy.isEnabled() || !level.isClientSide() || internalUse) return InteractionResult.PASS;
            Minecraft mc = Minecraft.getInstance();
            if (player != mc.player || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (restorePending) return InteractionResult.FAIL;
            if (player.getMainHandItem().is(Items.END_CRYSTAL) && isCrystalBase(level, hit.getBlockPos())) {
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (!Voxy.isEnabled() || !level.isClientSide() || internalUse) return InteractionResult.PASS;
            Minecraft mc = Minecraft.getInstance();
            if (player != mc.player || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (restorePending
                    || (entity instanceof EndCrystal && player.getMainHandItem().is(Items.END_CRYSTAL))) {
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });
    }

    /** Turned off with NumLock: put the hotbar back if we were mid-switch and forget everything. */
    public void stop(Minecraft mc) {
        if (restorePending && mc.player != null && restoreSlot >= 0 && restoreSlot <= 8) {
            mc.player.getInventory().setSelectedSlot(restoreSlot);
        }
        restorePending = false;
        restoreSlot = -1;
        release();
    }

    @Override
    public void tick(Minecraft mc) {
        tickCounter++;

        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null || mc.gameMode == null) {
            restorePending = false;
            release();
            return;
        }
        Inventory inventory = player.getInventory();

        // The obsidian slot was drawn for the frames since last tick: switch back now (always).
        if (restorePending) {
            restorePending = false;
            if (restoreSlot >= 0 && restoreSlot <= 8) inventory.setSelectedSlot(restoreSlot);
            restoreSlot = -1;
        }

        if (mc.screen != null || !mc.options.keyUse.isDown()) {
            release(); // right-click released: stop immediately
            return;
        }

        if (player.getMainHandItem().is(Items.END_CRYSTAL)) {
            armed = true;
            armedSlot = inventory.getSelectedSlot();
        }
        if (!armed) return;

        int crystalSlot = resolveCrystalSlot(inventory);
        if (crystalSlot < 0) {
            release();
            return;
        }
        int obsidianSlot = findInHotbar(inventory, Items.OBSIDIAN);

        BlockHitResult blockHit = mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK ? b : null;
        EntityHitResult entityHit = mc.hitResult instanceof EntityHitResult e ? e : null;

        updateTarget(player, level, inventory, blockHit, entityHit, obsidianSlot);
        if (targetPos == null) return; // nothing to work on yet: leave vanilla behaviour alone

        suppressVanillaUse(mc);
        boolean placedObsidian = runSequence(mc, player, level, inventory, crystalSlot, obsidianSlot, blockHit, entityHit);

        if (placedObsidian) {
            // Leave the obsidian slot selected so it is visibly drawn; switch back next tick.
            restorePending = true;
            restoreSlot = crystalSlot;
        } else if (inventory.getSelectedSlot() != crystalSlot) {
            inventory.setSelectedSlot(crystalSlot); // always finish the tick holding the end crystal
        }
    }

    /** Remembers what we are working on. Only ever updated from what the crosshair is really on. */
    private void updateTarget(LocalPlayer player, ClientLevel level, Inventory inventory,
                              BlockHitResult hit, EntityHitResult entityHit, int obsidianSlot) {
        // A crystal that is already there (crosshair on it): target the block below it, so it gets broken.
        if (entityHit != null && entityHit.getEntity() instanceof EndCrystal aimedCrystal) {
            BlockPos below = aimedCrystal.blockPosition().below();
            if (!below.equals(targetPos)) {
                targetPos = below.immutable();
                supportHit = null;
            }
            return;
        }
        if (hit == null) return;

        BlockPos hitPos = hit.getBlockPos();
        if (level.getBlockState(hitPos).is(Blocks.OBSIDIAN)) {
            // Existing obsidian: use it directly (never place over it).
            if (!hitPos.equals(targetPos)) {
                targetPos = hitPos.immutable();
                supportHit = null;
            }
            return;
        }
        if (obsidianSlot < 0) return;

        BlockPlaceContext context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND,
                inventory.getItem(obsidianSlot), hit);
        if (!context.canPlace()) return;
        targetPos = context.getClickedPos().immutable();
        supportHit = hit;
    }

    /** Returns true if obsidian was placed this tick (the obsidian slot stays selected for the display). */
    private boolean runSequence(Minecraft mc, LocalPlayer player, ClientLevel level, Inventory inventory,
                                int crystalSlot, int obsidianSlot, BlockHitResult blockHit, EntityHitResult entityHit) {
        BlockPos obsidianPos = targetPos;
        BlockPos above = obsidianPos.above();
        boolean actionReady = tickCounter - lastActionTick >= ACTION_DELAY_TICKS;

        // Adaptive: measure how long a placed crystal takes to show up on this client.
        if (pendingPlaceTick >= 0 && tickCounter - pendingPlaceTick > 6) pendingPlaceTick = -1;
        if (pendingPlaceTick >= 0 && findCrystal(level, above) != null) {
            placeSeenTicks = Math.max(1, Math.min(4, tickCounter - pendingPlaceTick));
            pendingPlaceTick = -1;
        }

        // 1) Break: only when the crosshair is actually on the crystal sitting on our obsidian.
        if (actionReady && entityHit != null && entityHit.getEntity() instanceof EndCrystal aimed
                && aimed.blockPosition().equals(above)) {
            boolean stale = aimed.getId() == lastAttackedId && tickCounter - lastAttackTick < 2;
            if (!stale) {
                mc.gameMode.attack(player, aimed);
                player.swing(InteractionHand.MAIN_HAND);
                lastAttackedId = aimed.getId();
                lastAttackTick = tickCounter;
                lastActionTick = tickCounter;
                return false; // one crystal action per gap
            }
        }

        // 2) Obsidian: only when it is actually missing, and never more often than the cooldown.
        boolean obsidianPresent = level.getBlockState(obsidianPos).is(Blocks.OBSIDIAN);
        if (!obsidianPresent && supportHit != null && obsidianSlot >= 0 && cooldownElapsed()
                && player.getEyePosition().distanceToSqr(supportHit.getLocation()) <= PLACE_RANGE_SQR) {
            lastObsidianNanos = System.nanoTime();
            useOnBlock(mc, player, inventory, obsidianSlot, supportHit);
            return true; // obsidian slot stays selected until next tick (visible switch)
        }
        if (!obsidianPresent) return false; // keep retrying on later ticks (after the cooldown)

        // 3) Crystal: only when the crosshair is on the target obsidian and no crystal is there yet.
        if (!actionReady) return false;
        if (blockHit == null || !blockHit.getBlockPos().equals(obsidianPos)) return false;
        if (!level.getBlockState(above).isAir()) return false;
        if (findCrystal(level, above) != null) return false;
        if (tickCounter - lastActionTick < placeSeenTicks) return false;

        useOnBlock(mc, player, inventory, crystalSlot, blockHit);
        lastActionTick = tickCounter;
        pendingPlaceTick = tickCounter;
        return false;
    }

    /** Selects the slot (real selected slot) and right-clicks through the vanilla path. */
    private void useOnBlock(Minecraft mc, LocalPlayer player, Inventory inventory, int slot, BlockHitResult hit) {
        if (inventory.getSelectedSlot() != slot) inventory.setSelectedSlot(slot);
        internalUse = true;
        try {
            InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            if (result.consumesAction()) player.swing(InteractionHand.MAIN_HAND);
        } finally {
            internalUse = false;
        }
    }

    /** Drains queued clicks and keeps vanilla's held-right-click repeat from clicking on top of us. */
    private void suppressVanillaUse(Minecraft mc) {
        while (mc.options.keyUse.consumeClick()) {
            // drain queued clicks so vanilla does not also place a crystal
        }
        if (!delayLookedUp) {
            delayLookedUp = true;
            try {
                Field f = Minecraft.class.getDeclaredField("rightClickDelay");
                f.setAccessible(true);
                rightClickDelayField = f;
            } catch (ReflectiveOperationException ignored) {
                // field not found: the click guards in register() still protect us
            }
        }
        if (rightClickDelayField != null) {
            try {
                rightClickDelayField.setInt(mc, 4);
            } catch (IllegalAccessException ignored) {
                // nothing to do
            }
        }
    }

    private static EndCrystal findCrystal(ClientLevel level, BlockPos above) {
        List<EndCrystal> crystals = level.getEntitiesOfClass(EndCrystal.class, new AABB(above));
        for (EndCrystal c : crystals) {
            if (c.blockPosition().equals(above)) return c;
        }
        return null;
    }

    private boolean cooldownElapsed() {
        return System.nanoTime() - lastObsidianNanos >= OBSIDIAN_COOLDOWN_NS;
    }

    private int resolveCrystalSlot(Inventory inventory) {
        if (armedSlot >= 0 && inventory.getItem(armedSlot).is(Items.END_CRYSTAL)) return armedSlot;
        armedSlot = findInHotbar(inventory, Items.END_CRYSTAL);
        return armedSlot;
    }

    private static int findInHotbar(Inventory inventory, Item item) {
        for (int i = 0; i < 9; i++) {
            if (inventory.getItem(i).is(item)) return i;
        }
        return -1;
    }

    private static boolean isCrystalBase(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.is(Blocks.OBSIDIAN) || state.is(Blocks.BEDROCK);
    }

    private void release() {
        armed = false;
        armedSlot = -1;
        targetPos = null;
        supportHit = null;
        pendingPlaceTick = -1;
    }
}
