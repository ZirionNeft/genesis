package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.inventory.InventoryComponent.Hotbar;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

/** Wolf protein binding for the ordinary raw wildmeat asset in Hytale 0.7.7. */
record WolfFood(Hotbar hotbar, short slot, ItemStack stack) {
    static final String RAW_WILDMEAT = "Food_Wildmeat_Raw";

    static WolfFood selected(Store<EntityStore> store, Ref<EntityStore> player) {
        if (player == null || !player.isValid()) return null;
        var hotbar = store.getComponent(player, Hotbar.getComponentType());
        if (hotbar == null) return null;
        short slot = hotbar.getActiveSlot();
        var inventory = hotbar.getInventory();
        if (slot < 0 || slot >= inventory.getCapacity()) return null;
        var stack = inventory.getItemStack(slot);
        return !ItemStack.isEmpty(stack) && RAW_WILDMEAT.equals(stack.getItemId()) && stack.isValid()
                && (stack.getMetadata() == null || stack.getMetadata().isEmpty())
                ? new WolfFood(hotbar, slot, stack) : null;
    }

    /** Runs on the player's world thread after a new admission and exact inventory check. */
    boolean takeOne(Store<EntityStore> store, Ref<EntityStore> player) {
        if (!equals(selected(store, player))) return false;
        return hotbar.getInventory().removeItemStackFromSlot(slot, stack, 1, true, true).succeeded();
    }

}
