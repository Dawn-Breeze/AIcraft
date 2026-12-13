package dev.aicraft.v1.mixin;

import dev.aicraft.v1.MachineRecording;
import net.minecraft.core.*;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;

@Mixin(ServerPlayerGameMode.class)
abstract class RecordedInteractions {
    @Shadow @Final protected ServerPlayer player;

    @Inject(method="useItemOn",at=@At("RETURN"))
    private void aicraft$used(ServerPlayer actor,Level world,ItemStack held,InteractionHand hand,
            BlockHitResult hit,CallbackInfoReturnable<InteractionResult> cir){
        if(cir.getReturnValue().consumesAction())MachineRecording.used(actor,hit.getBlockPos(),hit.getDirection());
    }

    @Inject(method="handleBlockBreakAction",at=@At("HEAD"),cancellable=true)
    private void aicraft$tap(BlockPos pos,ServerboundPlayerActionPacket.Action action,Direction face,int height,int seq,CallbackInfo ci){
        if(action==ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK&&MachineRecording.tap(player,pos,face)){
            player.connection.send(new net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket(player.level(),pos));
            ci.cancel();
        }
    }
}
