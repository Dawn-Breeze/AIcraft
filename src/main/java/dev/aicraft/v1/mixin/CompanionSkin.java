package dev.aicraft.v1.mixin;

import dev.aicraft.v1.client.LocalSkin;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.world.entity.player.PlayerSkin;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerInfo.class)
abstract class CompanionSkin {
    @Inject(method="getSkin",at=@At("HEAD"),cancellable=true)
    private void customSkin(CallbackInfoReturnable<PlayerSkin> result){
        var skin=LocalSkin.get(((PlayerInfo)(Object)this).getProfile().id());
        if(skin!=null)result.setReturnValue(skin);
    }
}
