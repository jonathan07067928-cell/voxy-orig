package dev.voxy.feature;

import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Right-click (once per press) while holding a Respawn Anchor:
 *  1. (only if no anchor at the target) the normal vanilla click places the anchor
 *  2. switch to Glowstone and charge it once
 *  3. switch to hotbar slot 9 and detonate it
 *  4. switch back to the Anchor slot
 * One step per tick so every hotbar switch is visible. All actions use normal
 * MultiPlayerGameMode interactions (real packets) aimed at the real crosshair target.
 */
public final class AnchorFeature implements VoxyFeature {
    private static final int DETONATE_SLOT = 8; // hotbar slot 9

    private enum Stage { IDLE, CHARGE, DETONATE, RESTORE }

    private Stage stage = Stage.IDLE;
    private BlockPos targetPos = null;
    private boolean waitForPlacement = false;
    private int savedSlot = -1;
    private int glowstoneSlot = -1;

    private boolean downLastTick = false;
    private boolean latched = false;      // true until right-click is released
    private boolean internalUse = false;  // true while WE call useItemOn

    public boolean isBusy() {
        return stage != Stage.IDLE;
    }

    /** Hooks the click so an existing anchor never gets a second anchor placed next to it. */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> onUseBlock(player, level, hand, hit));
    }

    private InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!level.isClientSide()) return InteractionResult.PASS;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer self = mc.player;
        if (self == null || player != self || hand != InteractionHand.MAIN_HAND || internalUse) {
            return InteractionResult.PASS;
        }
        if (stage != Stage.IDLE) return InteractionResult.FAIL; // sequence running: block other clicks

        // Only a fresh press, holding an anchor, nothing else going on.
        if (downLastTick || latched) return InteractionResult.PASS;
        if (!self.getMainHandItem().is(Items.RESPAWN_ANCHOR)) return InteractionResult.PASS;
        if (mc.screen != null || self.isSpectator() || self.isUsingItem()) return InteractionResult.PASS;

        Inventory inv = self.getInventory();
        int gs = findGlowstoneSlot(inv);
        boolean itemsOk = gs >= 0
                && !inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE)
                && !self.isShiftKeyDown();

        BlockPos clicked = hit.getBlockPos();
        BlockState clickedState = level.getBlockState(clicked);

        if (clickedState.is(Blocks.RESPAWN_ANCHOR)) {
            // Anchor already there: never place another one.
            if (itemsOk && clickedState.getValue(RespawnAnchorBlock.CHARGE) < 4) {
                begin(self, inv, gs, clicked, false);
            }
            return InteractionResult.FAIL;
        }

        // No anchor yet: let the normal click place it, then continue next tick.
        if (!itemsOk) return InteractionResult.PASS;
        BlockPos placePos = clickedState.canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
        if (!level.getBlockState(placePos).canBeReplaced()) return InteractionResult.PASS;
        begin(self, inv, gs, placePos, true);
        return InteractionResult.PASS;
    }

    private void begin(LocalPlayer player, Inventory inv, int glowSlot, BlockPos pos, boolean placing) {
        stage = Stage.CHARGE;
        targetPos = pos;
        waitForPlacement = placing;
        savedSlot = inv.getSelectedSlot();
        glowstoneSlot = glowSlot;
        latched = true;
    }

    @Override
    public void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        boolean down = mc.options.keyUse.isDown();

        if (player == null || mc.level == null || mc.gameMode == null) {
            reset();
            latched = false;
            downLastTick = down;
            return;
        }

        if (!down) latched = false;
        if (stage != Stage.IDLE) runStage(mc, player);
        downLastTick = down;
    }

    private void runStage(Minecraft mc, LocalPlayer player) {
        Inventory inv = player.getInventory();

        if (stage == Stage.RESTORE) {
            restoreSlot(inv);
            reset();
            return;
        }

        if (mc.screen != null || player.isUsingItem() || player.isSpectator()) {
            abort(inv);
            return;
        }

        // Anchor was placed by the normal click this tick; the crosshair updates next tick.
        if (waitForPlacement) {
            waitForPlacement = false;
            if (!mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)) reset();
            return;
        }

        BlockHitResult hit = anchorHit(mc);
        if (hit == null) { // looked away or anchor gone
            abort(inv);
            return;
        }
        BlockState state = mc.level.getBlockState(targetPos);

        if (stage == Stage.CHARGE) {
            if (state.getValue(RespawnAnchorBlock.CHARGE) >= 4
                    || !inv.getItem(glowstoneSlot).is(Items.GLOWSTONE)) {
                abort(inv);
                return;
            }
            inv.setSelectedSlot(glowstoneSlot);
            use(mc, player, hit);
            stage = Stage.DETONATE;
        } else if (stage == Stage.DETONATE) {
            if (inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
                abort(inv);
                return;
            }
            inv.setSelectedSlot(DETONATE_SLOT);
            use(mc, player, hit);
            stage = Stage.RESTORE;
        }
    }

    /** The real crosshair target, only if it is still the anchor we started with. */
    private BlockHitResult anchorHit(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit
                && blockHit.getType() == HitResult.Type.BLOCK
                && blockHit.getBlockPos().equals(targetPos)
                && mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)) {
            return blockHit;
        }
        return null;
    }

    private void use(Minecraft mc, LocalPlayer player, BlockHitResult hit) {
        internalUse = true;
        try {
            InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            if (result.consumesAction()) player.swing(InteractionHand.MAIN_HAND);
        } finally {
            internalUse = false;
        }
    }

    private int findGlowstoneSlot(Inventory inv) {
        for (int i = 0; i < DETONATE_SLOT; i++) {
            if (inv.getItem(i).is(Items.GLOWSTONE)) return i;
        }
        return -1;
    }

    private void restoreSlot(Inventory inv) {
        if (savedSlot >= 0 && savedSlot <= 8) inv.setSelectedSlot(savedSlot);
    }

    private void abort(Inventory inv) {
        restoreSlot(inv);
        reset();
    }

    private void reset() {
        stage = Stage.IDLE;
        targetPos = null;
        waitForPlacement = false;
        savedSlot = -1;
        glowstoneSlot = -1;
    }
}
