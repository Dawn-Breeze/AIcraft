package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

public final class DisplaySettings {
    private static final Path FILE=FabricLoader.getInstance().getConfigDir().resolve("aicraft-display.json");
    private static JsonObject preferences=read();
    private DisplaySettings(){}
    private static JsonObject read(){
        try{return MachineFiles.read(FILE);}
        catch(RuntimeException e){return new JsonObject();}
    }
    public static boolean enabled(String key){
        var setting=preferences.get(key);
        return setting!=null&&setting.isJsonPrimitive()&&setting.getAsJsonPrimitive().isBoolean()
                ?setting.getAsBoolean():true;
    }
    public static int number(String key,int fallback){
        try{return preferences.get(key).getAsInt();}catch(RuntimeException ex){return fallback;}
    }
    public static void numberSet(String key,int n){
        var next=preferences.deepCopy();next.addProperty(key,n);
        MachineFiles.write(FILE,next);preferences=next;
    }
    public static void toggle(String key){
        var next=preferences.deepCopy();
        next.addProperty(key,!enabled(key));
        MachineFiles.write(FILE,next);
        preferences=next;
    }
}
