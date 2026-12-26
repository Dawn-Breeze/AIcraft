package dev.aicraft.v1;

import net.fabricmc.api.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

/** T+C suspends a page without committing its draft. Esc remains local to the page. */
@Environment(EnvType.CLIENT)
public final class PanelSession {
    public interface Panel {
        default Screen suspendTarget(){return (Screen)this;}
    }
    private record Draft(MinecraftServer server,java.util.UUID owner,Screen screen){}
    private static Draft draft;
    private PanelSession(){}
    public static boolean valid(Minecraft mc){
        return mc.player!=null&&mc.getSingleplayerServer()!=null&&!mc.getSingleplayerServer().isPublished();
    }
    public static void tick(Minecraft mc){
        if(draft!=null&&(!valid(mc)||mc.getSingleplayerServer()!=draft.server()||!mc.player.getUUID().equals(draft.owner())))draft=null;
    }
    public static void toggle(Minecraft mc){
        tick(mc);
        var screen=mc.gui.screen();
        if(screen instanceof Panel panel){
            if(valid(mc))draft=new Draft(mc.getSingleplayerServer(),mc.player.getUUID(),panel.suspendTarget());
            mc.gui.setScreen(null);
        }else if(screen==null&&valid(mc))ControlScreen.open();
    }
    static boolean suspended(Screen screen){return draft!=null&&draft.screen()==screen;}
    static boolean restore(Minecraft mc){
        tick(mc);
        var saved=draft;draft=null;
        if(saved==null)return false;
        if(saved.screen() instanceof ProjectScreen project)project.updateFocus(mc);
        mc.gui.setScreen(saved.screen());
        return true;
    }
    static void confirm(Screen parent,String prompt,Runnable accept){
        var mc=Minecraft.getInstance();
        if(mc.gui.screen()!=parent)return;
        class Dialog extends ConfirmScreen implements Panel {
            Dialog(){
                super(ok->{
                    mc.gui.setScreen(parent);
                    if(ok&&valid(mc))accept.run();
                },Component.literal("确认操作"),Component.literal(prompt),Component.literal("确认"),Component.literal("取消"));
            }
            @Override public Screen suspendTarget(){return parent;}
            @Override public boolean isPauseScreen(){return false;}
            @Override public boolean keyPressed(KeyEvent key){
                if(key.isEscape()){mc.gui.setScreen(parent);return true;}
                return super.keyPressed(key);
            }
        }
        var dialog=new Dialog();
        mc.gui.setScreen(dialog);
        dialog.setDelay(5);
    }
}
