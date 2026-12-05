package dev.voxy.feature;

import dev.voxy.Voxy;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Right-click (once per press) on a Respawn Anchor, whatever item you hold:
 *  - charge 0: switch to Glowstone and charge it once; on the next tick switch to
 *    hotbar slot 9 and detonate it
 *  - already charged: skip charging, switch to hotbar slot 9 and detonate
 * Holding a Respawn Anchor with no anchor at the target still places one first (vanilla click),
 * then charges in the same tick and detonates on the next one.
 * Slot 9 stays selected afterward.
 *
 * Every click is sent with the REAL crosshair hit, calculated fresh with the game's own
 * pick function at the moment of the click. Nothing is saved from an earlier tick and no click
 * is constructed: if you are not looking at the anchor, nothing is sent.
 * Never starts while eating, drinking, blocking, holding End Crystals, or sneaking.
 * All packets are sent from inside the game tick, through the normal MultiPlayerGameMode methods.
 */
public final class AnchorFeature implements VoxyFeature {
    private static final int DETONATE_SLOT = 8; // hotbar slot 9
    private static final double REACH = 4.5;
    private static final double REACH_SQR = REACH * REACH;
    /** Ticks to keep looking for a freshly placed anchor under the crosshair (safety net). */
    private static final int PLACE_WAIT_TICKS = 3;

    private boolean pending = false;          // sequence running
    private boolean detonatePending = false;  // charge done, waiting to detonate
    private boolean placing = false;          // we let vanilla place the anchor, waiting to see it
    private int waited = 0;
    private BlockPos targetPos = null;
    private int glowstoneSlot = -1;           // -1 = anchor already charged, no charging needed

    private boolean downLastTick = false;
    private boolean latched = false;      // true until right-click is released
    private boolean internalUse = false;  // true while WE call useItemOn

    public boolean isBusy() {
        return pending;
    }

    /** Turned off with NumLock: forget any running sequence at once. */
    public void stop() {
        reset();
    }

    /** Hooks the click. */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> onUseBlock(player, level, hand, hit));
    }

    private InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!Voxy.isEnabled()) return InteractionResult.PASS;
        if (!level.isClientSide()) return InteractionResult.PASS;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer self = mc.player;
        if (self == null || player != self || hand != InteractionHand.MAIN_HAND || internalUse) {
            return InteractionResult.PASS;
        }
        if (pending) return InteractionResult.FAIL; // sequence running: block other clicks

        // Only a fresh press, nothing else going on.
        if (downLastTick || latched) return InteractionResult.PASS;
        if (mc.screen != null || self.isSpectator() || self.isUsingItem()) return InteractionResult.PASS;

        ItemStack held = self.getMainHandItem();
        boolean holdingAnchor = held.is(Items.RESPAWN_ANCHOR);
        Inventory inv = self.getInventory();
        boolean slot9Free = !inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE);

        BlockPos clicked = hit.getBlockPos();
        BlockState clickedState = level.getBlockState(clicked);

        // --- Anchor already placed: works with any item in hand. ---
        if (clickedState.is(Blocks.RESPAWN_ANCHOR)) {
            // With an anchor in hand, still never place a second one next to it.
            InteractionResult fallback = holdingAnchor ? InteractionResult.FAIL : InteractionResult.PASS;

            // Don't touch eating / drinking / blocking / crystal use / sneaking.
            if (held.is(Items.END_CRYSTAL) || usesItem(held) || usesItem(self.getOffhandItem())
                    || self.isShiftKeyDown() || !slot9Free) {
                return fallback;
            }

            if (clickedState.getValue(RespawnAnchorBlock.CHARGE) == 0) {
                int gs = findGlowstoneSlot(inv);
                if (gs < 0) return fallback; // nothing to charge with
                begin(gs, clicked, false);
            } else {
                begin(-1, clicked, false); // already charged: detonate only
            }
            return InteractionResult.FAIL; // our sequence replaces the vanilla click
        }

        // --- No anchor yet: only when holding one (place it, then charge and detonate). ---
        if (!holdingAnchor || usesItem(self.getOffhandItem())) return InteractionResult.PASS;
        int gs = findGlowstoneSlot(inv);
        if (gs < 0 || !slot9Free || self.isShiftKeyDown()) return InteractionResult.PASS;

        BlockPos placePos = clickedState.canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
        if (!level.getBlockState(placePos).canBeReplaced()) return InteractionResult.PASS;

        // Vanilla places the anchor with the normal click; we continue once it exists.
        begin(gs, placePos, true);
        return InteractionResult.PASS;
    }

    private void begin(int glowSlot, BlockPos pos, boolean placingFirst) {
        pending = true;
        detonatePending = false;
        placing = placingFirst;
        waited = 0;
        targetPos = pos.immutable();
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

        if (detonatePending) {
            detonate(mc, player); // second step, one tick after the charge
        } else if (pending) {
            if (glowstoneSlot < 0) {
                detonate(mc, player); // already charged: no charging step
            } else {
                charge(mc, player);
            }
        }
        downLastTick = down;
    }

    /** Step 1: visibly select Glowstone and charge the anchor once, using the real crosshair hit. */
    private void charge(Minecraft mc, LocalPlayer player) {
        Inventory inv = player.getInventory();

        if (mc.screen != null || player.isUsingItem() || player.isSpectator()
                || !inv.getItem(glowstoneSlot).is(Items.GLOWSTONE)
                || inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
            reset();
            return;
        }

        BlockHitResult hit = anchorHit(mc, player);
        if (hit == null) {
            // Safety net: the anchor may not be visible client-side yet. Otherwise stop.
            if (placing && ++waited <= PLACE_WAIT_TICKS) return;
            reset();
            return;
        }
        placing = false;

        // The slot packet is sent right before the use packet.
        inv.setSelectedSlot(glowstoneSlot);
        use(mc, player, hit);
        detonatePending = true; // detonation happens on the next tick (the Glowstone slot is drawn until then)
    }

    /** Step 2: select slot 9 and detonate, using the real crosshair hit. Slot 9 stays selected. */
    private void detonate(Minecraft mc, LocalPlayer player) {
        if (mc.screen != null || player.isSpectator() || player.isUsingItem()
                || player.getInventory().getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
            reset();
            return;
        }

        BlockHitResult hit = anchorHit(mc, player);
        if (hit == null) { // looked away or anchor gone: nothing is sent
            reset();
            return;
        }

        player.getInventory().setSelectedSlot(DETONATE_SLOT);
        use(mc, player, hit);
        reset();
    }

    /**
     * The real crosshair hit right now, calculated with the game's own pick function
     * (the same ray the game uses for mc.hitResult), only if it is on our anchor and within reach.
     * Because it is recalculated here, it is correct even in the same tick the anchor was placed.
     */
    private BlockHitResult anchorHit(Minecraft mc, LocalPlayer player) {
        if (targetPos == null || mc.level == null) return null;
        HitResult picked = player.pick(REACH, 1.0F, false);
        if (picked instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(targetPos)
                && mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)
                && player.getEyePosition().distanceToSqr(hit.getLocation()) <= REACH_SQR) {
            return hit;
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

    /** True for items you hold-to-use: food, drinks, shields, bows, etc. */
    private static boolean usesItem(ItemStack stack) {
        return !stack.isEmpty() && !stack.getUseAnimation().name().equals("NONE");
    }

    private int findGlowstoneSlot(Inventory inv) {
        for (int i = 0; i < DETONATE_SLOT; i++) {
            if (inv.getItem(i).is(Items.GLOWSTONE)) return i;
        }
        return -1;
    }

    private void reset() {
        pending = false;
        detonatePending = false;
        placing = false;
        waited = 0;
        targetPos = null;
        glowstoneSlot = -1;
    }
}
