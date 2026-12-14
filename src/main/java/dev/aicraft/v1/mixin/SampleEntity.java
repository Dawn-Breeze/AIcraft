package dev.aicraft.v1.mixin;

import dev.aicraft.v1.MachineRecording;
import net.minecraft.world.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Player.class)
abstract class SampleEntity {
    @Inject(method="interactOn",at=@At("RETURN"))
    private void aicraft$entity(Entity entity,InteractionHand hand,Vec3 point,CallbackInfoReturnable<InteractionResult> ci){
        if(ci.getReturnValue().consumesAction())
            MachineRecording.interacted((Player)(Object)this,entity,point);
    }
}
