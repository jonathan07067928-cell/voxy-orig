package dev.voxy.feature;

import dev.voxy.Voxy;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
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

/**
 * Right-click (once per press) on a Respawn Anchor, whatever item you hold:
 *  - charge 0: switch to Glowstone and charge it once, then (next rendered frame) switch to
 *    hotbar slot 9 and detonate it
 *  - already charged: skip charging, switch to hotbar slot 9 and detonate right away
 * Holding a Respawn Anchor with no anchor at the target still places one first (vanilla click),
 * then runs the same sequence. Slot 9 stays selected afterward.
 * Never starts while eating, drinking, blocking, holding End Crystals, or sneaking.
 * Every switch is a real selected-slot change, synced by vanilla right before the use packet.
 * All actions use normal MultiPlayerGameMode interactions (real packets).
 */
public final class AnchorFeature implements VoxyFeature {
    private static final int DETONATE_SLOT = 8; // hotbar slot 9

    private boolean pending = false;          // sequence running
    private boolean detonatePending = false;  // charge done, waiting to detonate
    private BlockPos targetPos = null;
    private BlockHitResult targetHit = null;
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

    /** Hooks the click and the frame hook for the detonation. */
    public void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> onUseBlock(player, level, hand, hit));
        // Runs after the hotbar was drawn this frame, so the Glowstone slot has been rendered.
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("voxy", "anchor_detonate"),
                (graphics, tickCounter) -> {
                    if (!Voxy.isEnabled()) return;
                    if (detonatePending) detonate(Minecraft.getInstance());
                });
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
                begin(gs, clicked, hit);
            } else {
                begin(-1, clicked, hit); // already charged: detonate only
            }
            return InteractionResult.FAIL; // our sequence replaces the vanilla click
        }

        // --- No anchor yet: only when holding one (place it, then charge and detonate). ---
        if (!holdingAnchor || usesItem(self.getOffhandItem())) return InteractionResult.PASS;
        int gs = findGlowstoneSlot(inv);
        if (gs < 0 || !slot9Free || self.isShiftKeyDown()) return InteractionResult.PASS;

        BlockPos placePos = clickedState.canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
        if (!level.getBlockState(placePos).canBeReplaced()) return InteractionResult.PASS;

        // Same face point and direction the crosshair will hit on the new anchor.
        begin(gs, placePos, new BlockHitResult(hit.getLocation(), hit.getDirection(), placePos, false));
        return InteractionResult.PASS;
    }

    private void begin(int glowSlot, BlockPos pos, BlockHitResult hit) {
        pending = true;
        detonatePending = false;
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

        if (detonatePending) {
            detonate(mc); // fallback: the frame hook did not run (e.g. HUD hidden)
        } else if (pending) {
            if (glowstoneSlot < 0) {
                detonate(mc); // already charged: no charging step
            } else {
                charge(mc, player);
            }
        }
        downLastTick = down;
    }

    /** Step 1 (click tick): visibly select Glowstone and charge the anchor once. */
    private void charge(Minecraft mc, LocalPlayer player) {
        Inventory inv = player.getInventory();

        if (mc.screen != null || player.isUsingItem() || player.isSpectator()
                || !mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)
                || !inv.getItem(glowstoneSlot).is(Items.GLOWSTONE)
                || inv.getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
            reset();
            return;
        }

        // The slot packet is sent right before the use packet.
        inv.setSelectedSlot(glowstoneSlot);
        use(mc, player, targetHit);
        detonatePending = true; // detonation happens on the next rendered frame
    }

    /** Step 2: select slot 9 and detonate. Slot 9 stays selected. */
    private void detonate(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null
                || mc.screen != null || player.isSpectator() || player.isUsingItem()
                || !mc.level.getBlockState(targetPos).is(Blocks.RESPAWN_ANCHOR)
                || player.getInventory().getItem(DETONATE_SLOT).is(Items.GLOWSTONE)) {
            reset();
            return;
        }

        player.getInventory().setSelectedSlot(DETONATE_SLOT);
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
        targetPos = null;
        targetHit = null;
        glowstoneSlot = -1;
    }
}
