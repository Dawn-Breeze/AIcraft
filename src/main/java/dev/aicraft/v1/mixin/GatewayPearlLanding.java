package dev.aicraft.v1.mixin;

import dev.aicraft.v1.PortalTransit;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ThrownEnderpearl.class)
abstract class GatewayPearlLanding {
    @Inject(method="onHit",at=@At("RETURN"))
    private void aicraft$recordLanding(HitResult hit,CallbackInfo callback) {
        PortalTransit.pearlLanded((ThrownEnderpearl)(Object)this);
    }
}
