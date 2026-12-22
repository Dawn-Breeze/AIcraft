package dev.aicraft.v1.mixin;

import dev.aicraft.v1.MachineRecording;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ResultSlot.class)
abstract class StationCraft {
    @Inject(method="onTake",at=@At("RETURN"))
    private void aicraft$crafted(Player player,ItemStack output,CallbackInfo ci){
        if(player instanceof net.minecraft.server.level.ServerPlayer actor)MachineRecording.crafted(actor,output);
    }
}
