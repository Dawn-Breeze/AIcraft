package dev.aicraft.v1.mixin;

import dev.aicraft.v1.PortableStorage;
import dev.aicraft.v1.CraftWork;
import dev.aicraft.v1.Discard;
import dev.aicraft.v1.RobotLook;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ItemEntity.class)
abstract class PortablePickup {
    @Inject(method="playerTouch",at=@At("HEAD"),cancellable=true,order=900)
    private void aicraft$ignoreDiscard(Player player,CallbackInfo ci){
        var drop=(ItemEntity)(Object)this;
        if(player instanceof ServerPlayer actor && (Discard.skipPickup(drop,actor)
                || RobotLook.forPlayer(player.getUUID())!=null && Discard.marked(drop)))ci.cancel();
    }
    @Inject(method="tryToMerge",at=@At("HEAD"),cancellable=true)
    private void aicraft$keepMarker(ItemEntity other,CallbackInfo ci){
        if(Discard.recent(other)||Discard.recent((ItemEntity)(Object)this)||Discard.marked(other)!=Discard.marked((ItemEntity)(Object)this))ci.cancel();
    }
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
