package dev.aicraft.v1.mixin;

import dev.aicraft.v1.WorldGuard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
abstract class PlayerPlacement {
    @Inject(method="placeBlock",at=@At("RETURN"))
    private void aicraft$rememberPlaced(BlockPlaceContext context,BlockState state,CallbackInfoReturnable<Boolean> result){
        if(result.getReturnValueZ()&&context.getPlayer() instanceof ServerPlayer player)
            WorldGuard.placed(player,context.getClickedPos(),state);
    }
}
