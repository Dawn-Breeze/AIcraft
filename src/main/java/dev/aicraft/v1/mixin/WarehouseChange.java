package dev.aicraft.v1.mixin;
import dev.aicraft.v1.StockIndex;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockEntity.class)
abstract class WarehouseChange {
    @Inject(method="setChanged()V",at=@At("TAIL"))
    private void aicraft$updated(CallbackInfo ci){
        var be=(BlockEntity)(Object)this;
        if(be instanceof net.minecraft.world.Container&&be.getLevel() instanceof ServerLevel level)
            StockIndex.changed(level,be.getBlockPos());
    }
}
