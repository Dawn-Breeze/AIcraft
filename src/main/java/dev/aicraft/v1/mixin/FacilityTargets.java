package dev.aicraft.v1.mixin;

import dev.aicraft.v1.WorldGuard;
import net.minecraft.world.entity.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;

@Mixin(Mob.class)
abstract class FacilityTargets {
    @Inject(method="canAttack(Lnet/minecraft/world/entity/LivingEntity;)Z",at=@At("HEAD"),cancellable=true)
    private void aicraft$ignoreCompanion(LivingEntity target,CallbackInfoReturnable<Boolean> ci){
        if(WorldGuard.avoid((Mob)(Object)this,target))ci.setReturnValue(false);
    }
    @Inject(method="setTarget",at=@At("HEAD"),cancellable=true)
    private void aicraft$keepFocus(LivingEntity target,CallbackInfo ci){
        if(WorldGuard.avoid((Mob)(Object)this,target))ci.cancel();
    }
}
