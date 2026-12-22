package dev.aicraft.v1.mixin;

import dev.aicraft.v1.client.ChatChord;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class MenuInput {
    @Inject(method="keyPress",at=@At("HEAD"),cancellable=true)
    private void aicraft$key(long window,int action,KeyEvent event,CallbackInfo ci){
        if(ChatChord.key(window,action,event))ci.cancel();
    }
    @Inject(method="charTyped",at=@At("HEAD"),cancellable=true)
    private void aicraft$character(long window,CharacterEvent event,CallbackInfo ci){
        if(ChatChord.character(window,event))ci.cancel();
    }
}
