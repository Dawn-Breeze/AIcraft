package dev.aicraft.v1.mixin;

import dev.aicraft.v1.WorldGuard;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WitherBoss.class)
abstract class FacilityHeads {
    @Inject(method="setAlternativeTarget",at=@At("HEAD"),cancellable=true)
    private void aicraft$keepFocus(int head,int id,CallbackInfo ci){
        var mob=(WitherBoss)(Object)this;
        if(id!=0&&!mob.level().isClientSide()&&mob.level().getEntity(id) instanceof LivingEntity e&&WorldGuard.avoid(mob,e))ci.cancel();
    }
}
