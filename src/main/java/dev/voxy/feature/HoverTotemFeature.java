package dev.voxy.feature;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Items;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Inventory screen only:
 *  - on opening it, the selected hotbar slot becomes slot 9 (selection only, nothing is moved)
 *  - hovering a Totem moves it to the offhand if that has no Totem, otherwise to hotbar
 *    slot 9 if that has no Totem. Existing Totems are never replaced.
 * Moves are normal inventory "swap" clicks (the same packet as pressing F or a number key
 * over a slot). The two game methods that were renamed between versions are looked up once at
 * startup, so a rename cannot break the build.
 */
public final class HoverTotemFeature implements VoxyFeature {
    private static final int HOTBAR_9_SLOT_INDEX = 8;  // inventory index of hotbar slot 9
    private static final int HOTBAR_9_MENU_ID = 44;    // menu slot id of hotbar slot 9
    private static final int OFFHAND_MENU_ID = 45;     // menu slot id of the offhand
    private static final int OFFHAND_BUTTON = 40;      // swap button meaning "offhand"
    private static final int ACTION_COOLDOWN_TICKS = 4;

    private Field hoveredSlotField;
    private Method clickMethod;
    private Object swapConstant;
    private boolean lookedUp = false;

    private InventoryScreen lastScreen = null;
    private long tickCounter = 0;
    private long nextActionTick = 0;

    @Override
    public void tick(Minecraft mc) {
        tickCounter++;

        if (!(mc.screen instanceof InventoryScreen screen)) {
            lastScreen = null;
            return;
        }
        LocalPlayer player = mc.player;
        if (player == null || mc.gameMode == null) return;
        Inventory inv = player.getInventory();

        // Just opened: select hotbar slot 9 (selection only; synced by vanilla's normal slot packet).
        if (screen != lastScreen) {
            lastScreen = screen;
            inv.setSelectedSlot(HOTBAR_9_SLOT_INDEX);
        }

        if (tickCounter < nextActionTick) return;

        AbstractContainerMenu menu = player.containerMenu;
        if (menu != screen.getMenu() || !menu.getCarried().isEmpty()) return;

        Slot hovered = getHoveredSlot(screen);
        if (hovered == null || !hovered.hasItem() || !hovered.getItem().is(Items.TOTEM_OF_UNDYING)) return;

        // Only main inventory + hotbar slots 1-8 (not crafting, armor, hotbar 9 or offhand).
        int slotId = menu.slots.indexOf(hovered);
        if (slotId < 9 || slotId >= HOTBAR_9_MENU_ID) return;

        int button;
        if (!player.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) {
            button = OFFHAND_BUTTON;
        } else if (!inv.getItem(HOTBAR_9_SLOT_INDEX).is(Items.TOTEM_OF_UNDYING)) {
            button = HOTBAR_9_SLOT_INDEX;
        } else {
            return; // both hands already have a Totem: never replace them
        }

        if (swap(mc, menu, slotId, button, player)) {
            nextActionTick = tickCounter + ACTION_COOLDOWN_TICKS; // no duplicate moves / packet spam
        }
    }

    private Slot getHoveredSlot(AbstractContainerScreen<?> screen) {
        lookUp();
        if (hoveredSlotField == null) return null;
        try {
            return (Slot) hoveredSlotField.get(screen);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private boolean swap(Minecraft mc, AbstractContainerMenu menu, int slotId, int button, Player player) {
        lookUp();
        if (clickMethod == null || swapConstant == null) return false;
        try {
            clickMethod.invoke(mc.gameMode, menu.containerId, slotId, button, swapConstant, player);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** Finds the hovered-slot field and the inventory-click method once. */
    private void lookUp() {
        if (lookedUp) return;
        lookedUp = true;

        for (Class<?> c = InventoryScreen.class; c != null && hoveredSlotField == null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() == Slot.class && f.getName().equals("hoveredSlot")) {
                    f.setAccessible(true);
                    hoveredSlotField = f;
                    break;
                }
            }
        }

        for (Method m : net.minecraft.client.multiplayer.MultiPlayerGameMode.class.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 5 && p[0] == int.class && p[1] == int.class && p[2] == int.class
                    && p[3].isEnum() && p[4] == Player.class) {
                for (Object constant : p[3].getEnumConstants()) {
                    if (((Enum<?>) constant).name().equals("SWAP")) {
                        m.setAccessible(true);
                        clickMethod = m;
                        swapConstant = constant;
                        return;
                    }
                }
            }
        }
    }
}
