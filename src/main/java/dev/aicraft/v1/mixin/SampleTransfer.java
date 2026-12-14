package dev.aicraft.v1.mixin;

import dev.aicraft.v1.MachineRecording;
import net.minecraft.world.inventory.*;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerMenu.class)
abstract class SampleTransfer {
    @Inject(method="clicked",at=@At("HEAD"))
    private void aicraft$before(int slot,int button,ContainerInput input,Player player,CallbackInfo ci){
        MachineRecording.clicked(player,(AbstractContainerMenu)(Object)this,false);
    }
    @Inject(method="clicked",at=@At("RETURN"))
    private void aicraft$after(int slot,int button,ContainerInput input,Player player,CallbackInfo ci){
        MachineRecording.clicked(player,(AbstractContainerMenu)(Object)this,true);
    }
}
