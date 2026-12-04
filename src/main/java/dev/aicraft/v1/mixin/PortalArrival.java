package dev.aicraft.v1.mixin;

import dev.aicraft.v1.PortalTransit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
abstract class PortalArrival {
    @Unique private PortalTransit.Departure aicraft$departure;

    @Inject(method="teleportToPortalDestination",at=@At("HEAD"))
    private void aicraft$beforePortal(ServerLevel source, TeleportTransition transition, CallbackInfo callback) {
        if ((Object)this instanceof ServerPlayer actor) aicraft$departure = PortalTransit.departing(actor, source);
    }

    @Inject(method="teleportToPortalDestination",at=@At("RETURN"))
    private void aicraft$afterPortal(ServerLevel source, TeleportTransition transition, CallbackInfo callback) {
        if ((Object)this instanceof ServerPlayer actor) PortalTransit.arrived(actor, aicraft$departure);
        aicraft$departure = null;
    }
}
