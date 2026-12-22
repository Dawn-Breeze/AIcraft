package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/** Client preferences only. Keep the original file intact for rollback. */
public final class DisplaySettings {
    private static final Path DIR=FabricLoader.getInstance().getConfigDir();
    private DisplaySettings(){}
    public static JsonObject read(boolean legacy){
        return MachineFiles.read(DIR.resolve(legacy?"aicraft-display.json":"aicraft-ui.json"));
    }
    public static void save(JsonObject root){
        MachineFiles.write(DIR.resolve("aicraft-ui.json"),root);
    }
}
