package dev.aicraft.v1.mixin;

import dev.aicraft.v1.client.ChatTaskPanel;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.input.MouseButtonEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChatScreen.class)
abstract class ChatTaskClick {
    @Inject(method="mouseClicked",at=@At("HEAD"),cancellable=true)
    private void aicraft$taskClick(MouseButtonEvent event,boolean doubleClick,CallbackInfoReturnable<Boolean> callback) {
        if (ChatTaskPanel.handleClick((ChatScreen)(Object)this,event,doubleClick)) callback.setReturnValue(true);
    }
}
