package dev.aicraft.v1.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import net.minecraft.resources.Identifier;
import net.minecraft.network.chat.Component;
import com.mojang.blaze3d.platform.InputConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Client-only HUD that mirrors the live scheduler feed. */
public final class AICraftClient implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("aicraft-hud");
    private static KeyMapping toggle;

    @Override
    public void onInitializeClient() {
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("aicraft", "trace"),
                new TraceHud());
        ClientSendMessageEvents.COMMAND.register(command -> {
            var client = Minecraft.getInstance();
            if (client.hasSingleplayerServer() && (command.equals("aicraft") || command.startsWith("aicraft "))) {
                client.gui.hud.getChat().addClientSystemMessage(Component.literal("[你] /" + command));
            }
        });
        var category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("aicraft", "main"));
        toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.aicraft.trace", InputConstants.Type.KEYBOARD, InputConstants.KEY_F9, category));
        var projects=KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.aicraft.projects",InputConstants.Type.KEYBOARD,InputConstants.KEY_F8,category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            LocalSkin.update(client);
            dev.aicraft.v1.LivePlacements.tick(client.level==null?null:client.level.dimension().identifier().toString());
            dev.aicraft.v1.ControlScreen.checkRecording(client);
            while(projects.consumeClick())dev.aicraft.v1.ControlScreen.open();
            while (toggle.consumeClick()) TraceHud.toggle();
        });
        LOG.info("event=aicraft_hud_ready key=F9");
    }
}
