package dev.aicraft.v1;

import dev.aicraft.v1.client.SettingsScreen;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/** The command and the model tab share the same masked credential editor. */
@Environment(EnvType.CLIENT)
final class ModelSettings {
    static void open(){
        var client=net.minecraft.client.Minecraft.getInstance();
        client.execute(()->ControlScreen.open("model",new SettingsScreen()));
    }
}
