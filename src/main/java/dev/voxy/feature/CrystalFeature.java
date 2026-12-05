package dev.voxy.feature;

import dev.voxy.Voxy;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.lang.reflect.Field;

/**
 * Holding End Crystal + holding right-click:
 *  - crosshair on obsidian/bedrock  -> break crystal in front / place crystal
 *  - crosshair on another block     -> place obsidian (500ms cooldown), visibly switching slots,
 *    then switch back and place the crystal on the very next rendered frame.
 *
 * Everything is derived fresh from the crosshair each tick; no target is ever cached.
 * All actions go through the normal MultiPlayerGameMode interaction methods (real packets).
 * Vanilla's own held right-click is held back while this module acts, so the server never
 * receives a vanilla click and a mod click for the same action.
 */
public final class CrystalFeature implements VoxyFeature {
    private static final long OBSIDIAN_COOLDOWN_NS = 500_000_000L; // exactly 500ms

    /** Minimum ticks between two attacks (2 ticks = at most 10 per second). Raise to slow down. */
    private static final int ATTACK_DELAY_TICKS = 2;
    /** Minimum ticks between two crystal placements (2 ticks = at most 10 per second). */
    private static final int PLACE_DELAY_TICKS = 2;
    /** After placing a crystal, wait this many ticks for it to appear before trying that block again. */
    private static final int CRYSTAL_RETRY_TICKS = 4;
    /** Normal block reach (squared); placements aimed further than this are skipped. */
    private static final double REACH_SQR = 4.5 * 4.5;

    private long tickCounter = 0;

    private boolean restoreNextTick = false;
    private int savedSlot = -1;

    // Obsidian attempt tracking
    private boolean hasObsidianAttempt = false;
    private long lastObsidianAttemptNs = 0;
    private BlockPos pendingObsidian = null; // block we tried to place, not yet confirmed
    private long noObsidianThroughTick = -1;

    // Crystal tracking
    private BlockPos pendingCrystalBase = null;
    private long pendingCrystalUntilTick = 0;
    private long lastAttackTick = -100;
    private long lastPlaceTick = -100;

    private boolean internalUse = false; // true while WE call useItemOn

    // Vanilla's private right-click repeat delay (looked up once, by name)
    private static Field rightClickDelayField;
    private static boolean delayLookedUp = false;

    /**
     * Vanilla's own right-click is cancelled whenever this module is the one acting:
     *  - between our obsidian placement and the switch back (Obsidian slot selected)
     *  - on a crystal, or on obsidian/bedrock, while holding End Crystals
     * Only our own clicks (marked internalUse) pass.
     * The frame hook switches back and places the crystal right after the Obsidian slot was drawn.
     */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!Voxy.isEnabled() || !level.isClientSide() || internalUse) return InteractionResult.PASS;
            Minecraft mc = Minecraft.getInstance();
            if (player != mc.player || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (restoreNextTick) return InteractionResult.FAIL;
            if (player.getMainHandItem().is(Items.END_CRYSTAL) && isCrystalBase(level, hit.getBlockPos())) {
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (!Voxy.isEnabled() || !level.isClientSide() || internalUse) return InteractionResult.PASS;
            Minecraft mc = Minecraft.getInstance();
            if (player != mc.player || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (restoreNextTick
                    || (entity instanceof EndCrystal && player.getMainHandItem().is(Items.END_CRYSTAL))) {
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("voxy", "crystal_restore"),
                (graphics, tickCounterDelta) -> onFrame(Minecraft.getInstance()));
    }

    /** Turned off with NumLock: put the hotbar back if we were mid-switch and forget everything. */
    public void stop(Minecraft mc) {
        if (restoreNextTick && mc.player != null && savedSlot >= 0 && savedSlot <= 8) {
            mc.player.getInventory().setSelectedSlot(savedSlot);
        }
        restoreNextTick = false;
        savedSlot = -1;
        pendingObsidian = null;
        pendingCrystalBase = null;
        hasObsidianAttempt = false;
    }

    /** Runs once per rendered frame (after the hotbar was drawn). */
    private void onFrame(Minecraft mc) {
        if (!Voxy.isEnabled() || !restoreNextTick) return;
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) return;

        // The Obsidian slot has now been drawn: switch back (visible) ...
        finishObsidian(player, tickCounter + 1);

        // ... and place the crystal right away on the freshly placed obsidian.
        if (mc.screen != null || player.isSpectator() || !mc.options.keyUse.isDown()) return;
        Inventory inv = player.getInventory();
        if (!inv.getItem(inv.getSelectedSlot()).is(Items.END_CRYSTAL)) return;
        if (mc.hitResult instanceof BlockHitResult blockHit
                && blockHit.getType() == HitResult.Type.BLOCK
                && isCrystalBase(mc.level, blockHit.getBlockPos())) {
            placeCrystal(mc, player, blockHit, blockHit.getBlockPos());
        }
    }

    private void finishObsidian(LocalPlayer player, long blockObsidianThroughTick) {
        restoreNextTick = false;
        if (savedSlot >= 0 && savedSlot <= 8) {
            player.getInventory().setSelectedSlot(savedSlot); // synced by vanilla before the next interaction
        }
        savedSlot = -1;
        lastPlaceTick = -100; // the crystal right after a fresh obsidian is not delayed
        // The crosshair may not have updated onto the new block yet: no new obsidian until it has.
        noObsidianThroughTick = blockObsidianThroughTick;
    }

    @Override
    public void tick(Minecraft mc) {
        tickCounter++;
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            restoreNextTick = false;
            pendingObsidian = null;
            pendingCrystalBase = null;
            hasObsidianAttempt = false;
            return;
        }
        Inventory inv = player.getInventory();

        // Confirm or expire the last obsidian attempt.
        if (pendingObsidian != null) {
            if (mc.level.getBlockState(pendingObsidian).is(Blocks.OBSIDIAN)) {
                pendingObsidian = null; // confirmed: the block is there
            } else if (System.nanoTime() - lastObsidianAttemptNs >= OBSIDIAN_COOLDOWN_NS) {
                pendingObsidian = null; // never appeared: a retry is allowed
            }
        }

        // Confirm or expire the last crystal placement.
        if (pendingCrystalBase != null) {
            AABB space = new AABB(pendingCrystalBase.above());
            if (!mc.level.getEntitiesOfClass(EndCrystal.class, space).isEmpty()
                    || tickCounter >= pendingCrystalUntilTick) {
                pendingCrystalBase = null; // crystal appeared (or timed out): next placement allowed
            }
        }

        // Fallback if no frame was drawn since the obsidian was placed: switch back now (visible),
        // then continue below so the crystal is placed in this same tick.
        if (restoreNextTick) {
            finishObsidian(player, tickCounter);
        }

        if (mc.screen != null || player.isSpectator() || !mc.options.keyUse.isDown()) return;
        if (!inv.getItem(inv.getSelectedSlot()).is(Items.END_CRYSTAL)) return;

        // While we act, keep vanilla's held-right-click repeat from firing its own clicks.
        holdBackVanillaRepeat(mc);

        HitResult hit = mc.hitResult;
        if (hit == null) return;

        if (hit instanceof EntityHitResult entityHit) {
            // Crosshair on a crystal that sits on obsidian/bedrock -> break it (paced).
            if (entityHit.getEntity() instanceof EndCrystal crystal
                    && isCrystalBase(mc.level, crystal.blockPosition().below())
                    && tickCounter - lastAttackTick >= ATTACK_DELAY_TICKS) {
                mc.gameMode.attack(player, crystal);
                player.swing(InteractionHand.MAIN_HAND);
                lastAttackTick = tickCounter;
                pendingCrystalBase = null; // this crystal is gone soon: allow the next one
            }
            return;
        }

        if (hit.getType() != HitResult.Type.BLOCK || !(hit instanceof BlockHitResult blockHit)) return;

        BlockPos pos = blockHit.getBlockPos();
        if (isCrystalBase(mc.level, pos)) {
            placeCrystal(mc, player, blockHit, pos);
        } else {
            placeObsidian(mc, player, inv, blockHit, pos);
        }
    }

    private void placeCrystal(Minecraft mc, LocalPlayer player, BlockHitResult hit, BlockPos base) {
        // Normal reach only.
        if (player.getEyePosition().distanceToSqr(hit.getLocation()) > REACH_SQR) return;

        // Keep a steady gap between placements.
        if (tickCounter - lastPlaceTick < PLACE_DELAY_TICKS) return;

        // Already placed one here and still waiting for it to show up: don't spam the server.
        if (pendingCrystalBase != null && pendingCrystalBase.equals(base)
                && tickCounter < pendingCrystalUntilTick) return;

        BlockPos above = base.above();
        if (!mc.level.getBlockState(above).isAir()) return;
        AABB space = new AABB(above).expandTowards(0, 1, 0);
        if (!mc.level.getEntities((Entity) null, space, e -> true).isEmpty()) return;

        use(mc, player, hit);
        lastPlaceTick = tickCounter;
        pendingCrystalBase = base.immutable();
        pendingCrystalUntilTick = tickCounter + CRYSTAL_RETRY_TICKS;
    }

    private void placeObsidian(Minecraft mc, LocalPlayer player, Inventory inv, BlockHitResult hit, BlockPos clicked) {
        if (tickCounter <= noObsidianThroughTick) return;

        // Normal reach only.
        if (player.getEyePosition().distanceToSqr(hit.getLocation()) > REACH_SQR) return;

        // Exact 500ms between attempts.
        long now = System.nanoTime();
        if (hasObsidianAttempt && now - lastObsidianAttemptNs < OBSIDIAN_COOLDOWN_NS) return;

        BlockPos target = clicked.relative(hit.getDirection());
        BlockState targetState = mc.level.getBlockState(target);

        // Never place a second obsidian where one already exists.
        if (targetState.is(Blocks.OBSIDIAN)) return;
        // Still waiting to see whether our last attempt at this exact block went through.
        if (pendingObsidian != null && pendingObsidian.equals(target)) return;
        if (!targetState.canBeReplaced()) return;

        int obsidianSlot = -1;
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.OBSIDIAN)) { obsidianSlot = i; break; }
        }
        if (obsidianSlot < 0) return;

        hasObsidianAttempt = true;
        lastObsidianAttemptNs = now;
        pendingObsidian = target.immutable();
        savedSlot = inv.getSelectedSlot();
        inv.setSelectedSlot(obsidianSlot);

        // useItemOn syncs the new slot to the server first, then sends the place packet.
        use(mc, player, hit);

        restoreNextTick = true; // switch back on the next drawn frame (visible), then place the crystal
    }

    /** Our own click through the normal interaction method (allowed past the guards above). */
    private void use(Minecraft mc, LocalPlayer player, BlockHitResult hit) {
        internalUse = true;
        try {
            InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            if (result.consumesAction()) player.swing(InteractionHand.MAIN_HAND);
        } finally {
            internalUse = false;
        }
    }

    /** Keeps vanilla's held-right-click repeat timer above zero so it doesn't click on top of us. */
    private static void holdBackVanillaRepeat(Minecraft mc) {
        if (!delayLookedUp) {
            delayLookedUp = true;
            try {
                Field f = Minecraft.class.getDeclaredField("rightClickDelay");
                f.setAccessible(true);
                rightClickDelayField = f;
            } catch (ReflectiveOperationException ignored) {
                // field not found: the click guards above still protect us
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

    private static boolean isCrystalBase(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.is(Blocks.OBSIDIAN) || state.is(Blocks.BEDROCK);
    }
}
