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
    // Only reject contradictions with an explicit final quantity. Free text never authorizes a write.
    static void verifyTotal(ServerPlayer actor,JsonObject args,JsonObject objective,String checkpoint) {
        String item=Tools.optionalId(args,"item");
        if(item==null || !args.has("target"))return;
        int target=Tools.integer(args.get("target"),"target",1,256);
        int have=Prospecting.carried(actor,BuiltInRegistries.ITEM.getValue(Identifier.parse(item)),item);
        if(have<=0)return;
        if(objective!=null && objective.get("items") instanceof JsonObject items && items.has(item)
                && !objective.has("pos") && !objective.has("machine")) {
            int total=items.get(item).getAsInt();
            if(total>0 && target==total+have)throw mismatch(total,have);
        }
        if(checkpoint==null || !"minecraft:obsidian".equals(item) || !checkpoint.contains("黑曜石"))return;
        var match=java.util.regex.Pattern.compile("(?:补齐|凑齐|攒够|补足|收集至|采集至) *(?:至|到)? *(?:至少)? *([0-9]{1,3}) *块").matcher(checkpoint);
        while(match.find()){
            int total=Integer.parseInt(match.group(1));
            if(total>0 && target==total+have)throw mismatch(total,have);
        }
    }
    private static IllegalArgumentException mismatch(int total,int have){
        return new IllegalArgumentException("GATHER_TARGET_IS_FINAL_TOTAL target="+total+" current="+have+" remaining="+Math.max(0,total-have));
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
        defaults(out,item,y,level.getMinY(),level.getMaxY(),level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD));
        if(!out.has("chunkRadius"))out.addProperty("chunkRadius",2);
        out.addProperty("amount",target);
        return out;
    }
    static void defaults(JsonObject out,String item,int y,int floor,int ceiling,boolean overworld){
        int low=y-48, high=y+24;
        if(overworld){
            switch(source(item)){
                case "minecraft:diamond_ore" -> {low=-64;high=16;}
                case "minecraft:redstone_ore","minecraft:gold_ore" -> {low=-64;high=32;}
                case "minecraft:lapis_ore" -> {low=-64;high=64;}
                case "minecraft:iron_ore" -> {low=-32;high=Math.max(56,y+24);}
                case "minecraft:copper_ore" -> {low=-16;high=112;}
                case "minecraft:coal_ore" -> {low=0;high=Math.max(128,y+24);}
                case "minecraft:emerald_ore" -> {low=-16;high=256;}
            }
        }

        if(!out.has("minY"))out.addProperty("minY",Math.clamp(low,floor,
                out.has("maxY")?Tools.integer(out.get("maxY"),"maxY",floor,ceiling):ceiling));
        if(!out.has("maxY"))out.addProperty("maxY",Math.clamp(high,
                Tools.integer(out.get("minY"),"minY",floor,ceiling),ceiling));
    }
}
