package dev.aicraft.v1.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.minecraft.client.Minecraft;

import net.minecraft.resources.Identifier;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Client-only HUD that mirrors the live scheduler feed. */
public final class AICraftClient implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("aicraft-hud");

    @Override
    public void onInitializeClient() {
        UiOptions.load();
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("aicraft","info"),TraceHud::draw);
        ClientSendMessageEvents.COMMAND.register(command -> {
            var client = Minecraft.getInstance();
            if (client.hasSingleplayerServer() && (command.equals("aicraft") || command.startsWith("aicraft "))) {
                client.gui.hud.getChat().addClientSystemMessage(Component.literal("[你] /" + command));
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            LocalSkin.update(client);
            dev.aicraft.v1.LivePlacements.tick(client.level==null?null:client.level.dimension().identifier().toString());
            dev.aicraft.v1.ControlScreen.checkRecording(client);
            dev.aicraft.v1.PanelSession.tick(client);
            ChatChord.tick(client);
        });
    }
}
