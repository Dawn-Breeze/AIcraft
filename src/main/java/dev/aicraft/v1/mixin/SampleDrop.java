package dev.aicraft.v1.mixin;

import dev.aicraft.v1.MachineRecording;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.util.Prediction;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
abstract class SampleDrop {
    @Inject(method="drop(Lnet/minecraft/world/item/ItemStack;ZLnet/minecraft/util/Prediction;)Lnet/minecraft/world/entity/item/ItemEntity;",at=@At("RETURN"))
    private void aicraft$drop(ItemStack item,boolean scatter,Prediction mode,CallbackInfoReturnable<ItemEntity> ci){
        if(!scatter&&ci.getReturnValue()!=null)MachineRecording.thrown((ServerPlayer)(Object)this,ci.getReturnValue().getItem());
    }
}
