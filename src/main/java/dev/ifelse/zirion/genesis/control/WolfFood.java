package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.codec.ExtraInfo;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.inventory.InventoryComponent.Hotbar;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

/** Exact hotbar snapshot for a food debit. Species suitability is checked by the server registry. */
record WolfFood(Hotbar hotbar, short slot, ItemStack stack) {
    static WolfFood selected(Store<EntityStore> store, Ref<EntityStore> player) {
        if (player == null || !player.isValid()) return null;
        var hotbar = store.getComponent(player, Hotbar.getComponentType());
        if (hotbar == null) return null;
        short slot = hotbar.getActiveSlot();
        var inventory = hotbar.getInventory();
        if (slot < 0 || slot >= inventory.getCapacity()) return null;
        var stack = inventory.getItemStack(slot);
        if (ItemStack.isEmpty(stack) || !stack.isValid()) return null;
        var metadata = ItemStack.CODEC.encode(stack, new ExtraInfo()).getDocument("Metadata", null);
        return metadata == null || metadata.isEmpty() ? new WolfFood(hotbar, slot, stack) : null;
    }

    /** Runs on the player's world thread after a new admission and exact inventory check. */
    boolean takeOne(Store<EntityStore> store, Ref<EntityStore> player) {
        if (!equals(selected(store, player))) return false;
        return hotbar.getInventory().removeItemStackFromSlot(slot, stack, 1, true, true).succeeded();
    }

}
