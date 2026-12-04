package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.phys.AABB;

/** Read-only inventory totals in an explicitly configured cuboid. */
final class MachineInventory {
    private MachineInventory() {}

    record Requirement(String item, String form, int min) {}
    record Reading(String item, String form, int min, long count) {
        boolean enough() { return count >= min; }
    }
    record Report(String dimension, List<Integer> min, List<Integer> max, int containers, int loadedChunks,
                  int totalChunks, int unknownInventories, boolean complete, List<Reading> requirements,
                  Map<String, Long> loose, Map<String, Long> boxed, Map<String, Long> fullBoxes) {
        boolean ready() { return requirements.stream().allMatch(Reading::enough); }
    }

    static JsonObject command(ServerLevel world, Knowledge knowledge, String text, boolean supplies) {
        var args=text.strip().split("\\s+",7);
        if (args.length < 6) throw new IllegalArgumentException("请提供两个角点坐标 x1 y1 z1 x2 y2 z2。");
        var zone = new JsonObject();
        zone.add("min", AICraft.JSON.toJsonTree(List.of(Integer.parseInt(args[0]),Integer.parseInt(args[1]),Integer.parseInt(args[2]))));
        zone.add("max", AICraft.JSON.toJsonTree(List.of(Integer.parseInt(args[3]),Integer.parseInt(args[4]),Integer.parseInt(args[5]))));
        zone.addProperty("dimension", WorldAccess.dimension(world));
        var items=new JsonArray();
        if (args.length==7) {
            for (String entry : args[6].split("[;；]")) {
                var words=entry.strip().split("\\s+");
                if (words.length<1 || words[0].isBlank() || words.length>2) throw new IllegalArgumentException("物品格式为 物品名 [最低数量]。");
                var item=new JsonObject();
                item.addProperty("item",words[0]);
                item.addProperty("min",words.length==2 ? Integer.parseInt(words[1]) : supplies ? 1 : 0);
                items.add(item);
            }
        }
        zone.add("items",items);
        return prepare(world,knowledge,zone,supplies);
    }

    static JsonObject prepare(ServerLevel world, Knowledge knowledge, JsonObject zone, boolean supplies) {
        BlockPos a=Tools.position(zone,"min"), b=Tools.position(zone,"max");
        var min=minimum(a,b);
        var max=new BlockPos(Math.max(a.getX(),b.getX()),Math.max(a.getY(),b.getY()),Math.max(a.getZ(),b.getZ()));
        if (!world.getWorldBorder().isWithinBounds(min) || !world.getWorldBorder().isWithinBounds(max)
                || world.isOutsideBuildHeight(min) || world.isOutsideBuildHeight(max)
                || (long)max.getX()-min.getX()>255 || (long)max.getY()-min.getY()>255 || (long)max.getZ()-min.getZ()>255) {
            throw new IllegalArgumentException("库存区域超出世界或每轴 256 格的范围。");
        }
        var items=zone.has("items") ? zone.getAsJsonArray("items") : new JsonArray();
        if (items.size()>16 || supplies && items.isEmpty()) throw new IllegalArgumentException("补充区域须给出 1 至 16 种消耗品。");
        var rules=new ArrayList<Requirement>();
        for (var raw : items) {
            var row=raw.getAsJsonObject();
            var term=BoxedItems.term(Tools.string(row,"item",128));
            String form=row.has("form") ? Tools.string(row,"form",16) : term.form();
            if (!List.of(BoxedItems.LOOSE,BoxedItems.BOXED,BoxedItems.FULL).contains(form)
                    || !term.prefix().isEmpty() && !form.equals(term.form())) throw new IllegalArgumentException("物品包装形式与名称冲突。");
            int count=row.has("min") ? Tools.integer(row.get("min"),"min",supplies?1:0,1_000_000) : supplies?1:0;
            var rule=new Requirement(knowledge.itemId(term.name()),form,count);
            if (rules.stream().anyMatch(existing -> existing.item.equals(rule.item) && existing.form.equals(rule.form))) {
                throw new IllegalArgumentException("每种物品包装形式只能配置一个数量阈值。");
            }
            rules.add(rule);
        }
        return AICraft.JSON.toJsonTree(Map.of("dimension",WorldAccess.dimension(world),"min",WorldAccess.coords(min),
                "max",WorldAccess.coords(max),"items",rules)).getAsJsonObject();
    }

    static Report read(MinecraftServer server, JsonObject zone) {
        String dimension=Tools.string(zone,"dimension",96);
        var world=MachineFiles.level(server,dimension);
        BlockPos min=Tools.position(zone,"min"), max=Tools.position(zone,"max");
        int total=((max.getX()>>4)-(min.getX()>>4)+1)*((max.getZ()>>4)-(min.getZ()>>4)+1);
        int loaded=0;
        var totals=new Totals();
        if (world!=null) {
            for (int x=min.getX()>>4; x<=max.getX()>>4; x++) {
                for (int z=min.getZ()>>4; z<=max.getZ()>>4; z++) {
                    var chunk=world.getChunkSource().getChunkNow(x,z);
                    if (chunk==null) continue;
                    loaded++;
                    for (var entry : chunk.getBlockEntities().entrySet()) {
                        if (inside(entry.getKey(),min,max) && entry.getValue() instanceof Container container) totals.add(container);
                    }
                }
            }
            var box=new AABB(min.getX(),min.getY(),min.getZ(),max.getX()+1,max.getY()+1,max.getZ()+1);
            for (var entity : world.getEntities((Entity)null,box,e -> e instanceof Container)) {
                if (!inside(entity.blockPosition(),min,max)) continue;
                var pos=entity.blockPosition();
                if (world.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4)==null) continue;
                // Read unopened inventory vehicles without unpacking their loot tables.
                if (entity instanceof net.minecraft.world.entity.vehicle.ContainerEntity vehicle && vehicle.getContainerLootTable()!=null) {
                    totals.unknown++;
                    continue;
                }
                totals.add((Container)entity);
            }
        }
        var rules=new ArrayList<Reading>();
        for (var raw : zone.getAsJsonArray("items")) {
            var item=AICraft.JSON.fromJson(raw,Requirement.class);
            var counts=switch(item.form) {
                case BoxedItems.BOXED -> totals.boxed;
                case BoxedItems.FULL -> totals.full;
                default -> totals.loose;
            };
            rules.add(new Reading(item.item,item.form,item.min,counts.getOrDefault(item.item,0L)));
        }
        return new Report(dimension,WorldAccess.coords(min),WorldAccess.coords(max),totals.containers,loaded,total,
                totals.unknown,loaded==total && totals.unknown==0,rules,limit(totals.loose),limit(totals.boxed),limit(totals.full));
    }

    private static Map<String,Long> limit(Map<String,Long> counts) {
        var visible=new TreeMap<String,Long>();
        counts.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(32)
                .forEach(item -> visible.put(item.getKey(),item.getValue()));
        return visible;
    }

    private static BlockPos minimum(BlockPos a,BlockPos b) {
        return new BlockPos(Math.min(a.getX(),b.getX()),Math.min(a.getY(),b.getY()),Math.min(a.getZ(),b.getZ()));
    }

    private static boolean inside(BlockPos pos,BlockPos min,BlockPos max) {
        return pos.getX()>=min.getX() && pos.getX()<=max.getX() && pos.getY()>=min.getY() && pos.getY()<=max.getY()
                && pos.getZ()>=min.getZ() && pos.getZ()<=max.getZ();
    }

    private static final class Totals {
        final Map<String,Long> loose=new TreeMap<>(), boxed=new TreeMap<>(), full=new TreeMap<>();
        int containers, unknown;
        void add(Container inventory) {
            containers++;
            if (inventory instanceof RandomizableContainerBlockEntity loot && loot.getLootTable()!=null) {
                unknown++;
                return;
            }
            for (int slot=0; slot<inventory.getContainerSize(); slot++) {
                var stack=inventory.getItem(slot);
                if (stack.isEmpty()) continue;
                loose.merge(WorldAccess.item(stack),(long)stack.getCount(),Long::sum);
                var payload=BoxedItems.contents(stack);
                if (payload==null) continue;
                boxed.merge(payload.item(),(long)stack.getCount(),Long::sum);
                if (payload.full()) full.merge(payload.item(),(long)stack.getCount(),Long::sum);
            }
        }
    }
}
