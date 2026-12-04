package dev.aicraft.v1.mixin;

import dev.aicraft.v1.CraftWork;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemEntity.class)
public abstract class CraftingPickup {
    @Inject(method="playerTouch",at=@At("HEAD"),cancellable=true)
    private void aicraft$craftFeed(Player player,CallbackInfo callback) {
        if (player instanceof net.minecraft.server.level.ServerPlayer && CraftWork.deferPickup(player,(ItemEntity)(Object)this)) callback.cancel();
    }
}
