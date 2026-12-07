package dev.aicraft.v1.mixin;

import dev.aicraft.v1.PortableCarrier;
import dev.aicraft.v1.PortableStorage;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Inventory.class)
abstract class PortableInventory implements PortableCarrier {
    @Unique private PortableStorage aicraft$portable;

    @Override public PortableStorage aicraft$portableStorage() { return aicraft$portable; }
    @Override public void aicraft$portableStorage(PortableStorage storage) { aicraft$portable = storage; }

    @Inject(method = "isUsableForCrafting", at = @At("HEAD"), cancellable = true)
    private static void aicraft$excludePortableGear(ItemStack stack, CallbackInfoReturnable<Boolean> ci) {
        if (PortableStorage.reserved(stack)) ci.setReturnValue(false);
    }

    @Inject(method = "removeFromSelected", at = @At("HEAD"), cancellable = true)
    private void aicraft$protectSelectedGear(boolean wholeStack, CallbackInfoReturnable<ItemStack> ci) {
        if (aicraft$portable != null && PortableStorage.reserved(((Inventory)(Object)this).getSelectedItem()))
            ci.setReturnValue(ItemStack.EMPTY);
    }
}
