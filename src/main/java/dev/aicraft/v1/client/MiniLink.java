package dev.aicraft.v1.client;

import com.google.gson.JsonElement;
import java.lang.reflect.Method;
import java.util.*;
import static dev.aicraft.v1.client.UiOptions.*;

/** Resolve foreign classes only after MiniHUD actually submits a list. Never edit its files. */
public final class MiniLink {
    private record Bridge(Map<UiOption,Object> entries,Object main,Method enabled,Method read,Method write,
                          Object manager,Method notifyChange) {}
    private static Bridge bridge;
    private static boolean unavailable;
    private static Object field(String group,String name) throws ReflectiveOperationException {
        return Class.forName("fi.dy.masa.minihud.config.Configs$"+group).getField(name).get(null);
    }
    private static Bridge detect() throws ReflectiveOperationException {
        var entries=Map.of(ALIGN,field("Generic","HUD_ALIGNMENT"),X,field("Generic","TEXT_POS_X"),
                Y,field("Generic","TEXT_POS_Y"),SCALE,field("Generic","FONT_SCALE"),
                SHADOW,field("Generic","USE_FONT_SHADOW"),BACK,field("Generic","USE_TEXT_BACKGROUND"),
                BG,field("Colors","TEXT_BACKGROUND_COLOR"),TEXT,field("Colors","TEXT_COLOR"));
        var main=field("Generic","MAIN_RENDERING_TOGGLE");
        var api=Class.forName("fi.dy.masa.malilib.config.IConfigBase");
        var manager=Class.forName("fi.dy.masa.malilib.config.ConfigManager");
        return new Bridge(entries,main,main.getClass().getMethod("getBooleanValue"),
                api.getMethod("getAsJsonElement"),api.getMethod("setValueFromJsonElement",JsonElement.class),
                manager.getMethod("getInstance").invoke(null),manager.getMethod("onConfigsChanged",String.class));
    }
    private static void fallback(Throwable cause){
        bridge=null;unavailable=true;
        AICraftClient.LOG.warn("MiniHUD 配置接口不兼容，使用独立信息行",cause);
    }
    static boolean joined(){return bridge!=null&&LINK.getBooleanValue();}
    static boolean drawing(){
        if(!joined())return false;
        try{return (boolean)bridge.enabled.invoke(bridge.main);}
        catch(ReflectiveOperationException|LinkageError|RuntimeException e){fallback(e);return false;}
    }
    static String status(){
        if(!LINK.getBooleanValue())return "独立样式";
        return joined()?"共享样式 · 对齐、偏移、字号和文字样式同时作用于 MiniHUD":"独立样式 · 尚未检测到兼容的 MiniHUD 信息行";
    }
    static boolean shared(UiOption option){return joined()&&bridge.entries.containsKey(option);}
    static UiOption value(UiOption option){
        if(!shared(option))return option;
        try{
            UiOption copy=option.copyDefault();
            var element=(JsonElement)bridge.read.invoke(bridge.entries.get(option));
            if(!copy.parse(element.getAsString()))throw new IllegalArgumentException(option.id);
            return copy;
        }catch(ReflectiveOperationException|LinkageError|RuntimeException e){fallback(e);return option;}
    }
    static void commit(UiOption own,UiOption edited){
        if(own==edited||!shared(own))return;
        try{
            bridge.write.invoke(bridge.entries.get(own),edited.primitive());
            bridge.notifyChange.invoke(bridge.manager,"minihud");
        }catch(ReflectiveOperationException|LinkageError|RuntimeException e){fallback(e);}
    }
    public static List<String> append(List<String> original){
        if(!LINK.getBooleanValue()||unavailable)return original;
        if(bridge==null)try{bridge=detect();}
        catch(ReflectiveOperationException|LinkageError|RuntimeException e){fallback(e);return original;}
        if(!drawing())return original;
        var extra=TraceHud.lines(value(SCALE).getDoubleValue(),original.size());
        if(!joined()||extra.isEmpty())return original;
        var combined=new ArrayList<>(original);combined.addAll(extra);return combined;
    }
}
