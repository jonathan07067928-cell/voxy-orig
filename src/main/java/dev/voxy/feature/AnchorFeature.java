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

/**
 * Right-click (once per press) while holding a Respawn Anchor:
 *  1. (only if no anchor at the target) the normal vanilla click places the anchor
 *  2. switch to Glowstone and charge it once
 *  3. switch to hotbar slot 9 and detonate it (slot 9 stays selected)
 * Everything happens in the same tick as the click. All actions use normal
 * MultiPlayerGameMode interactions (real packets, sent in order).
 */
public final class AnchorFeature implements VoxyFeature {
    private static final int DETONATE_SLOT = 8; // hotbar slot 9

    private boolean pending = false;
    private BlockPos targetPos = null;
    private BlockHitResult targetHit = null;
    private int glowstoneSlot = -1;

    private boolean downLastTick = false;
    private boolean latched = false;      // true until right-click is released
    private boolean internalUse = false;  // true while WE call useItemOn

    public boolean isBusy() {
        return pending;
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
        if (pending) return InteractionResult.FAIL; // sequence running: block other clicks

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
                begin(gs, clicked, hit);
            }
            return InteractionResult.FAIL;
        }

        // No anchor yet: let the normal click place it, then charge/detonate in this same tick.
        if (!itemsOk) return InteractionResult.PASS;
        BlockPos placePos = clickedState.canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
        if (!level.getBlockState(placePos).canBeReplaced()) return InteractionResult.PASS;

        // Same face point and direction the crosshair will hit on the new anchor.
        begin(gs, placePos, new BlockHitResult(hit.getLocation(), hit.getDirection(), placePos, false));
        return InteractionResult.PASS;
    }

    private void begin(int glowSlot, BlockPos pos, BlockHitResult hit) {
        pending = true;
        targetPos = pos;
        targetHit = hit;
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
        if (pending) run(mc, player);
        downLastTick = down;
    }

    private void run(Minecraft mc, LocalPlayer player) {
        Inventory inv = player.getInventory();

        if (mc.screen != null || player.isUsingItem() || player.isSpectator()
                || !mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)
                || !inv.getItem(glowstoneSlot).is(Items.GLOWSTONE)
                || inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
            reset();
            return;
        }

        // Charge with exactly 1 Glowstone (the slot packet is sent right before the use packet).
        inv.setSelectedSlot(glowstoneSlot);
        use(mc, player, targetHit);

        // Switch to slot 9 and detonate. Slot 9 stays selected afterward.
        inv.setSelectedSlot(DETONATE_SLOT);
        use(mc, player, targetHit);

        reset();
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

    private void reset() {
        pending = false;
        targetPos = null;
        targetHit = null;
        glowstoneSlot = -1;
    }
}
