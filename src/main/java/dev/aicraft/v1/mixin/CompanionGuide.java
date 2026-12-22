package dev.aicraft.v1.mixin;

import dev.aicraft.v1.client.WorldGuide;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelExtractor.class)
abstract class CompanionGuide {
    @Inject(method="extractEntity",at=@At("RETURN"),require=1)
    private void aicraft$outline(Entity entity,float partialTick,CallbackInfoReturnable<EntityRenderState> result){
        WorldGuide.outline(entity,result.getReturnValue());
    }

    @Inject(method="extractGizmos",at=@At("HEAD"),require=1)
    private void aicraft$path(CallbackInfo ci){
        WorldGuide.draw(Minecraft.getInstance(),(LevelExtractor)(Object)this);
    }
}
