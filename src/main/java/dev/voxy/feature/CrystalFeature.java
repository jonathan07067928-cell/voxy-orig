package dev.voxy.feature;

import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Holding End Crystal + holding right-click:
 *  - crosshair on obsidian/bedrock  -> break crystal in front / place crystal
 *    (at normal Minecraft speed: one action every 4 ticks, like vanilla right-click repeat)
 *  - crosshair on another block     -> place obsidian (500ms cooldown), visibly switching slots,
 *    then the crystal is placed right away on the next tick after switching back.
 *
 * Everything is derived fresh from the crosshair each tick; no target is ever cached.
 * All actions go through the normal MultiPlayerGameMode interaction methods (real packets).
 */
public final class CrystalFeature implements VoxyFeature {
    private static final long OBSIDIAN_COOLDOWN_NS = 500_000_000L; // exactly 500ms
    /** Vanilla repeats a held right-click every 4 ticks, so we use the same spacing. */
    private static final int CRYSTAL_ACTION_DELAY_TICKS = 4;

    private boolean restoreNextTick = false;
    private int savedSlot = -1;
    private int crystalCooldownTicks = 0;

    // Obsidian attempt tracking
    private boolean hasObsidianAttempt = false;
    private long lastObsidianAttemptNs = 0;
    private BlockPos pendingObsidian = null; // block we tried to place, not yet confirmed
    private boolean skipObsidianThisTick = false;

    private boolean internalUse = false; // true while WE call useItemOn

    /**
     * While the Obsidian slot is selected (between our placement and the switch back),
     * vanilla's own held right-click must not place anything. Only our own clicks pass.
     */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!level.isClientSide() || internalUse || !restoreNextTick) return InteractionResult.PASS;
            Minecraft mc = Minecraft.getInstance();
            if (player != mc.player || hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            return InteractionResult.FAIL;
        });
    }

    @Override
    public void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            restoreNextTick = false;
            pendingObsidian = null;
            hasObsidianAttempt = false;
            return;
        }
        Inventory inv = player.getInventory();

        if (crystalCooldownTicks > 0) crystalCooldownTicks--;
        skipObsidianThisTick = false;

        // Confirm or expire the last obsidian attempt.
        if (pendingObsidian != null) {
            if (mc.level.getBlockState(pendingObsidian).is(Blocks.OBSIDIAN)) {
                pendingObsidian = null; // confirmed: the block is there
            } else if (System.nanoTime() - lastObsidianAttemptNs >= OBSIDIAN_COOLDOWN_NS) {
                pendingObsidian = null; // never appeared: a retry is allowed
            }
        }

        // Step 2 of obsidian placement: visibly switch back to the crystals (always, even if key released).
        // Then continue below in the same tick so the crystal is placed immediately.
        if (restoreNextTick) {
            restoreNextTick = false;
            if (savedSlot >= 0 && savedSlot <= 8) {
                inv.setSelectedSlot(savedSlot); // synced by vanilla before the next interaction
            }
            savedSlot = -1;
            crystalCooldownTicks = 0; // allow the instant crystal after obsidian
            // The crosshair may not have updated onto the new block yet: never place obsidian this tick.
            skipObsidianThisTick = true;
        }

        if (mc.screen != null || player.isSpectator() || !mc.options.keyUse.isDown()) return;
        if (!inv.getItem(inv.getSelectedSlot()).is(Items.END_CRYSTAL)) return;

        HitResult hit = mc.hitResult;
        if (hit == null) return;

        if (hit instanceof EntityHitResult entityHit) {
            // Crosshair on a crystal that sits on obsidian/bedrock -> break it (normal speed).
            if (crystalCooldownTicks == 0
                    && entityHit.getEntity() instanceof EndCrystal crystal
                    && isCrystalBase(mc.level, crystal.blockPosition().below())) {
                mc.gameMode.attack(player, crystal);
                player.swing(InteractionHand.MAIN_HAND);
                crystalCooldownTicks = CRYSTAL_ACTION_DELAY_TICKS;
            }
            return;
        }

        if (hit.getType() != HitResult.Type.BLOCK || !(hit instanceof BlockHitResult blockHit)) return;

        BlockPos pos = blockHit.getBlockPos();
        if (isCrystalBase(mc.level, pos)) {
            if (crystalCooldownTicks == 0) {
                placeCrystal(mc, player, blockHit, pos);
            }
        } else {
            placeObsidian(mc, player, inv, blockHit, pos);
        }
    }

    private void placeCrystal(Minecraft mc, LocalPlayer player, BlockHitResult hit, BlockPos base) {
        BlockPos above = base.above();
        if (!mc.level.getBlockState(above).isAir()) return;
        AABB space = new AABB(above).expandTowards(0, 1, 0);
        if (!mc.level.getEntities((Entity) null, space, e -> true).isEmpty()) return;

        use(mc, player, hit);
        crystalCooldownTicks = CRYSTAL_ACTION_DELAY_TICKS;
    }

    private void placeObsidian(Minecraft mc, LocalPlayer player, Inventory inv, BlockHitResult hit, BlockPos clicked) {
        if (skipObsidianThisTick) return;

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

        restoreNextTick = true; // switch back next tick (visible), then place the crystal at once
    }

    /** Our own click through the normal interaction method (allowed past the guard above). */
    private void use(Minecraft mc, LocalPlayer player, BlockHitResult hit) {
        internalUse = true;
        try {
            InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            if (result.consumesAction()) player.swing(InteractionHand.MAIN_HAND);
        } finally {
            internalUse = false;
        }
    }

    private static boolean isCrystalBase(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.is(Blocks.OBSIDIAN) || state.is(Blocks.BEDROCK);
    }
}
