package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/** Map a requested inventory result to compatible sources. Loot itself always comes from the game. */
final class ResourceGoal {
    static final String TOOL="resource.gather";
    private static final Map<String,String> ORES=Map.of(
        "raw_iron","iron_ore","raw_copper","copper_ore","raw_gold","gold_ore","coal","coal_ore",
        "diamond","diamond_ore","lapis_lazuli","lapis_ore","emerald","emerald_ore","redstone","redstone_ore");
    static String source(String item) {
        if(!item.startsWith("minecraft:"))return item;
        String name=item.substring(10);
        return "minecraft:"+switch(name){
            case "flint" -> "gravel";
            case "cobblestone" -> "stone";
            case "cobbled_deepslate" -> "deepslate";
            case "quartz" -> "nether_quartz_ore";
            case "gold_nugget" -> "nether_gold_ore";
            default -> ORES.getOrDefault(name,name);
        };
    }
    static boolean compatible(String block,String item){
        String primary=source(item);
        return block.equals(primary) || primary.startsWith("minecraft:") && ORES.containsValue(primary.substring(10))
                && block.equals("minecraft:deepslate_"+primary.substring(10));
    }
    static boolean requiresSilk(String block){
        return block.endsWith("_ore")||Set.of("minecraft:stone","minecraft:deepslate","minecraft:grass_block",
                "minecraft:mycelium","minecraft:ice","minecraft:packed_ice","minecraft:blue_ice",
                "minecraft:glowstone","minecraft:sea_lantern","minecraft:glass",
                "minecraft:clay","minecraft:bookshelf","minecraft:snow_block","minecraft:gilded_blackstone",
                "minecraft:amethyst_cluster","minecraft:ender_chest","minecraft:podzol").contains(block)
                ||block.endsWith("_glass")||block.endsWith("_glass_pane")||block.endsWith("_coral_block");
    }
    // When both output and source are known, resolve the loot before starting the first dig.
    static void bindDrop(JsonObject args,JsonObject objective){
        if(objective==null || args.has("drop"))return;
        var targets=objective.getAsJsonObject("items");
        String block=Tools.optionalId(args,"block");
        if(block==null || targets.has(block))return;
        for(String id:targets.keySet())if(compatible(block,id)){
            args.addProperty("drop",id);
            return;
        }
    }
    static JsonObject expand(ServerPlayer actor,JsonObject args){
        String item=Tools.optionalId(args,"item");
        if(item==null||!BuiltInRegistries.ITEM.containsKey(Identifier.parse(item)))throw new IllegalArgumentException("UNKNOWN_RESOURCE_ITEM");
        int target=Tools.integer(args.get("target"),"target",1,256);
        var out=args.deepCopy();
        out.remove("item");
        out.addProperty("drop",item);
        out.addProperty("block",source(item));
        if(!out.has("center"))out.add("center",AICraft.JSON.toJsonTree(WorldAccess.coords(actor.blockPosition())));
        var level=actor.level();
        int y=Tools.position(out,"center").getY();
        if(!out.has("minY"))out.addProperty("minY",Math.max(level.getMinY(),y-48));
        if(!out.has("maxY"))out.addProperty("maxY",Math.min(level.getMaxY(),y+24));
        if(!out.has("chunkRadius"))out.addProperty("chunkRadius",2);
        out.addProperty("amount",target);
        return out;
    }
}
