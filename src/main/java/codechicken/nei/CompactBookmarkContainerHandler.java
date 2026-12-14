package codechicken.nei;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;

import codechicken.nei.api.IBookmarkContainerHandler;

/**
 * Pulls bookmark items from a container's storage into the player's inventory with as few clicks as possible: pick the
 * stack up once, place the wanted amount (one left click when the whole stack is wanted, one right click per item
 * otherwise), then put the rest back once. Pulling 8 items from a stack takes 10 clicks instead of 24.
 * <p>
 * Used for containers where the one-item-at-a-time pull loses items on the cursor, such as the Tinkers' Construct
 * Crafting Station with a side inventory.
 */
public class CompactBookmarkContainerHandler implements IBookmarkContainerHandler {

    @Override
    public void pullBookmarkItemsFromContainer(GuiContainer guiContainer, ArrayList<ItemStack> bookmarkItems) {
        final List<Slot> slots = guiContainer.inventorySlots.inventorySlots;
        final List<Integer> storageSlots = getStorageSlots(guiContainer);
        final EntityPlayer player = guiContainer.mc.thePlayer;

        for (ItemStack bookmarkItem : bookmarkItems) {
            for (int index : storageSlots) {

                if (bookmarkItem.stackSize <= 0) {
                    break;
                }

                if (player.inventory.getItemStack() != null) {
                    return; // something is still on the cursor: stop instead of making it worse
                }

                final Slot slot = slots.get(index);
                final ItemStack stack = slot.getStack();

                if (stack != null && DefaultBookmarkContainerHandler.matches(bookmarkItem, stack)
                        && slot.canTakeStack(player)) {
                    bookmarkItem.stackSize -= pullFromSlot(
                            guiContainer,
                            index,
                            Math.min(bookmarkItem.stackSize, stack.stackSize));
                }
            }
        }
    }

    /** @return number of items placed into the player's inventory */
    protected int pullFromSlot(GuiContainer guiContainer, int fromIndex, int amount) {
        final InventoryPlayer inventory = guiContainer.mc.thePlayer.inventory;
        int moved = 0;

        FastTransferManager.clickSlot(guiContainer, fromIndex, 0); // pick up the stack

        while (moved < amount && inventory.getItemStack() != null) {
            final ItemStack held = inventory.getItemStack();
            final int remaining = amount - moved;
            final int destIndex = findPlayerSlot(guiContainer, held);

            if (destIndex < 0) {
                break;
            }

            final Slot dest = guiContainer.inventorySlots.inventorySlots.get(destIndex);
            final int limit = Math.min(dest.getSlotStackLimit(), held.getMaxStackSize());
            final int room = dest.getHasStack() ? limit - dest.getStack().stackSize : limit;
            final int before = held.stackSize;

            // a left click places min(held, room); use it only when that is not more than wanted
            if (Math.min(before, room) <= remaining) {
                FastTransferManager.clickSlot(guiContainer, destIndex, 0);
            } else {
                FastTransferManager.clickSlot(guiContainer, destIndex, 1);
            }

            final ItemStack after = inventory.getItemStack();
            final int placed = before - (after == null ? 0 : after.stackSize);

            if (placed <= 0) {
                break;
            }

            moved += placed;
        }

        if (inventory.getItemStack() != null) {
            FastTransferManager.clickSlot(guiContainer, fromIndex, 0); // put the rest back
        }

        if (inventory.getItemStack() != null) {
            FastTransferManager.dropHeldItem(guiContainer);
        }

        return moved;
    }

    /** Main inventory slot (not armor) that can take {@code held}: a matching stack with room first, then empty. */
    protected static int findPlayerSlot(GuiContainer guiContainer, ItemStack held) {
        final List<Slot> slots = guiContainer.inventorySlots.inventorySlots;
        int empty = -1;

        for (int i = 0; i < slots.size(); i++) {
            final Slot slot = slots.get(i);

            if (!(slot.inventory instanceof InventoryPlayer) || slot.getSlotIndex() >= 36 || !slot.isItemValid(held)) {
                continue;
            }

            final ItemStack stack = slot.getStack();

            if (stack == null) {
                if (empty < 0) {
                    empty = i;
                }
            } else if (stack.isItemEqual(held) && ItemStack.areItemStackTagsEqual(stack, held)
                    && stack.stackSize < Math.min(slot.getSlotStackLimit(), stack.getMaxStackSize())) {
                        return i;
                    }
        }

        return empty;
    }
}
