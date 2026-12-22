package dev.aicraft.v1.client;

import dev.aicraft.v1.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.*;
import static com.mojang.blaze3d.platform.InputConstants.*;
import static dev.aicraft.v1.client.UiOptions.*;

/** Consume one ordered T+C chord per press. Delay a literal T only while it could be the prefix. */
public final class ChatChord {
    private static boolean prefix,chat,consumed;
    private static Screen start;
    private static CharacterEvent letter;
    private static final Set<String> held=new LinkedHashSet<>();
    private static void reset(){
        prefix=chat=consumed=false;start=null;letter=null;held.clear();
    }
    static void tick(Minecraft mc){
        if(!mc.isWindowActive()||mc.player==null||mc.gui.overlay()!=null)reset();
    }
    static String name(KeyEvent event){
        String key=getKey(event).getName().toUpperCase(Locale.ROOT);
        return key.replace("KEY.KEYBOARD.","").replace('.','_');
    }
    private static boolean plain(KeyEvent event){
        return !event.hasControlDown()&&!event.hasAltDown()&&!event.hasShiftDown();
    }
    public static boolean character(long window,CharacterEvent event){
        var mc=Minecraft.getInstance();
        if(window!=0&&window!=mc.getWindow().handle())return false;
        int c=Character.toLowerCase(event.codepoint());
        if(consumed&&(c=='t'||c=='c'))return true;
        if(prefix&&start!=null&&mc.gui.screen()==start&&c=='t'){
            if(letter==null)letter=event;
            return true;
        }
        return false;
    }
    private static void finish(Minecraft mc){
        var previous=start;var typed=letter;boolean open=chat;
        prefix=chat=false;start=null;letter=null;
        if(mc.gui.screen()!=previous||consumed)return;
        if(previous!=null&&typed!=null)previous.charTyped(typed);
        else if(open)mc.gui.openChatScreen(ChatComponent.ChatMethod.MESSAGE);
    }
    public static boolean key(long window,int action,KeyEvent event){
        var mc=Minecraft.getInstance();
        if(window!=0&&window!=mc.getWindow().handle())return false;
        if(!mc.isWindowActive()||mc.player==null||mc.gui.overlay()!=null){reset();return false;}
        int k=event.key();
        var screen=mc.gui.screen();
        if(action==RELEASE){
            held.remove(name(event));
            if(k==KEY_T){
                boolean swallow=chat||consumed;
                if(prefix)finish(mc);
                consumed=false;
                return swallow;
            }
            return false;
        }
        if(consumed&&(k==KEY_T||k==KEY_C))return true;
        if(action!=PRESS)return prefix&&k==KEY_T&&chat;
        if(prefix&&screen!=start){reset();}
        if(screen!=null&&!(screen instanceof PanelSession.Panel))return false;
        if(screen==null&&!PanelSession.valid(mc))return false;
        if(prefix&&k==KEY_C&&plain(event)){
            consumed=true;finish(mc);held.clear();
            PanelSession.toggle(mc);
            return true;
        }
        if(prefix&&k!=KEY_T){
            finish(mc);
            if(mc.gui.screen()!=screen)return false;
        }
        if(k==KEY_T&&plain(event)){
            start=screen;prefix=true;
            chat=screen==null&&mc.options.keyChat.matches(event);
            return chat||screen instanceof SettingsScreen settings&&settings.capturing();
        }
        if(screen!=null||k==KEY_F8||k==KEY_F9)return false;
        held.add(name(event));
        String binding=String.join(",",held);
        for(var option:keys){
            if(!option.keys.equalsIgnoreCase(binding))continue;
            if(option==TASKS)return ControlScreen.shortcut("tasks");
            if(option==PACK)return ControlScreen.shortcut("body");
            if(option==NEW)return ControlScreen.shortcut("compose");
            if(option==PAUSE)return ControlScreen.toggleTask();
            option.toggleBooleanValue();UiOptions.save();return true;
        }
        return false;
    }
}
