package dev.aicraft.v1.mixin;

import dev.aicraft.v1.PortableStorage;
import dev.aicraft.v1.CraftWork;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ItemEntity.class)
abstract class PortablePickup {
    @Redirect(method = "playerTouch", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z"))
    private boolean aicraft$overflowIntoPortableStorage(Inventory inventory,ItemStack stack) {
        boolean accepted = inventory.add(stack);
        if (!stack.isEmpty() && inventory.player instanceof ServerPlayer actor && !CraftWork.feedingPickup(actor)) {
            var storage = PortableStorage.of(inventory);
            if (storage != null && storage.storeOverflow(actor,stack)) return true;
        }
        return accepted;
    }
}
