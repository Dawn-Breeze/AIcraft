package dev.aicraft.v1.mixin;

import dev.aicraft.v1.RobotLook;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Player.class)
abstract class CompanionName {
    @Inject(method="getDisplayName",at=@At("HEAD"),cancellable=true)
    private void displayName(CallbackInfoReturnable<Component> result){
        var look=RobotLook.forPlayer(((Player)(Object)this).getUUID());
        if(look!=null&&!look.name().isBlank())result.setReturnValue(Component.literal(look.name()));
    }
}
