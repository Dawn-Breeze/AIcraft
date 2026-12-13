package dev.aicraft.v1.mixin;

import com.mojang.brigadier.ParseResults;
import dev.aicraft.v1.MachineRecording;
import net.minecraft.commands.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(Commands.class)
abstract class RecordedCommands {
    @ModifyVariable(method="performCommand",at=@At("HEAD"),argsOnly=true,ordinal=0)
    private ParseResults<CommandSourceStack> aicraft$observe(ParseResults<CommandSourceStack> parsed){
        return MachineRecording.observe(parsed);
    }
}
