package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

final class WorldAccess {
    static BlockState state(ServerLevel world, BlockPos pos) {
        if (world.isOutsideBuildHeight(pos) || !world.getWorldBorder().isWithinBounds(pos)) return null;
        var chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    static String id(BlockState state) { return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(); }
    static String item(ItemStack stack) { return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(); }
    static List<Integer> coords(BlockPos pos) { return List.of(pos.getX(), pos.getY(), pos.getZ()); }
    static String dimension(ServerLevel world) { return world.dimension().identifier().toString(); }

    static Map<String, String> properties(BlockState state) {
        var values = new java.util.TreeMap<String, String>();
        for (var property : state.getProperties()) {
            values.put(property.getName(), propertyValue(state, property));
        }
        return values;
    }

    private static <T extends Comparable<T>> String propertyValue(
            BlockState state, net.minecraft.world.level.block.state.properties.Property<T> property) {
        return property.getName(state.getValue(property));
    }

    static Map<String, Object> block(ServerLevel world, BlockPos pos) {
        return block(world, pos, false);
    }

    static Map<String, Object> block(ServerLevel world, BlockPos pos, boolean includeData) {
        var result = new LinkedHashMap<String, Object>();
        result.put("position", coords(pos));
        result.put("dimension", dimension(world));
        result.put("gameTime", world.getGameTime());
        if(!MachineAccess.permitted(world,pos,"read")){result.put("protected",true);return result;}
        var state = state(world, pos);
        result.put("loaded", state != null);
        if (state != null) {
            result.put("block", id(state));
            result.put("state", state.toString());
            var chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            result.put("properties", properties(state));
            var blockEntity = chunk.getBlockEntity(pos);
            if (blockEntity != null) {
                result.put("blockEntityType", BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType()).toString());
                boolean processing = hasProcessing(blockEntity);
                if (includeData || processing) {
                    var tag = blockEntity.saveWithoutMetadata(world.registryAccess());
                    if (processing) result.put("processing", processing(blockEntity, tag));
                    if (includeData) {
                        var fields = new java.util.TreeMap<String, String>();
                        var omitted = new ArrayList<String>();
                        int remaining = 3000;
                        for (String key : new java.util.TreeSet<>(tag.keySet())) {
                            String value = tag.get(key).toString();
                            if (key.length() + value.length() > remaining) omitted.add(key);
                            else {
                                fields.put(key, value);
                                remaining -= key.length() + value.length();
                            }
                        }
                        result.put("blockEntityData", fields);
                        if (!omitted.isEmpty()) result.put("omittedDataFields", omitted);
                    }
                }
            }
            if (blockEntity instanceof Container container) {
                if (container instanceof RandomizableContainerBlockEntity randomized && randomized.getLootTable() != null) {
                    result.put("inventory", Map.of("status", "UNOPENED_LOOT"));
                } else {
                    result.put("inventory", inventory(world, container));
                }
            }
        }
        return result;
    }

    static boolean hasProcessing(net.minecraft.world.level.block.entity.BlockEntity entity) {
        return entity instanceof net.minecraft.world.level.block.entity.BrewingStandBlockEntity
                || entity instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
    }

    static Map<String, Object> processing(
            net.minecraft.world.level.block.entity.BlockEntity entity, net.minecraft.nbt.CompoundTag tag) {
        if (entity instanceof net.minecraft.world.level.block.entity.BrewingStandBlockEntity) {
            int ticks = tag.getIntOr("BrewTime", 0);
            return Map.of("kind", "brewing", "brewing", ticks > 0, "remainingBrewTicks", ticks,
                    "totalBrewTicks", tag.getIntOr("total_brew_time", 400),
                    "remainingFuelUses", tag.getIntOr("Fuel", 0), "totalFuelUses", tag.getIntOr("total_fuel", 20),
                    "speedMultiplier", tag.getFloatOr("speed_multiplier", 1));
        }
        int remaining = tag.getIntOr("lit_time_remaining", 0);
        return Map.of("kind", "furnace", "burning", remaining > 0, "remainingBurnTicks", remaining,
                "totalBurnTicks", tag.getIntOr("lit_total_time", 0), "cookProgressTicks", tag.getIntOr("cooking_time_spent", 0),
                "totalCookTicks", tag.getIntOr("cooking_total_time", 0), "speedMultiplier", tag.getFloatOr("speed_multiplier", 1));
    }

    static Map<String, Object> inventory(ServerLevel world, Container container) {
        var slots = new ArrayList<Map<String, Object>>();
        var totals = new java.util.TreeMap<String, Integer>();
        for (int i = 0; i < container.getContainerSize(); i++) {
            var stack = container.getItem(i);
            if (stack.isEmpty()) continue;
            String kind = item(stack);
            totals.merge(kind, stack.getCount(), Integer::sum);
            var entry = ItemFacts.stack(world, stack);
            entry.put("slot", i);
            slots.add(entry);
        }
        return Map.of("slotCount", container.getContainerSize(), "emptySlots", container.getContainerSize() - slots.size(),
                "totals", totals, "occupied", slots);
    }

    static Map<String, Object> body(ServerPlayer player) {
        var summary = new LinkedHashMap<String, Object>();
        summary.put("dimension", dimension(player.level()));
        summary.put("feet", coords(player.blockPosition()));
        summary.put("position", List.of(player.getX(), player.getY(), player.getZ()));
        summary.put("health", player.getHealth());
        summary.put("air",player.getAirSupply());
        summary.put("inWater",player.isInWater());
        summary.put("submerged",player.isEyeInFluid(net.minecraft.tags.FluidTags.WATER));
        summary.put("food", player.getFoodData().getFoodLevel());
        summary.put("grounded", player.onGround());
        summary.put("environment",TerrainEnvironment.sample(player.level(),player.blockPosition()));
        summary.put("yaw", player.getYRot());
        summary.put("pitch", player.getXRot());
        if (player.onGround()) {
            var supporting = player.getOnPos();
            var state = state(player.level(), supporting);
            if (state != null) summary.put("support", Map.of("position", coords(supporting), "block", id(state)));
        }
        var backpack = new LinkedHashMap<String, Object>();
        var slots = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 36; i++) {
            var stack = player.getInventory().getItem(i);
            if (!stack.isEmpty()) {
                var entry = ItemFacts.stack(player.level(), stack);
                entry.put("slot", i);
                if (PortableStorage.reserved(stack)) entry.put("protectedGear",true);
                slots.add(entry);
            }
        }
        for (var slot : List.of(net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST,
                net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET,
                net.minecraft.world.entity.EquipmentSlot.OFFHAND)) {
            var stack = player.getItemBySlot(slot);
            backpack.put(slot.name(), ItemFacts.stack(player.level(), stack));
        }
        summary.put("backpack", Map.of("selected", player.getInventory().getSelectedSlot(), "occupied", slots, "equipment", backpack));
        var portable = PortableStorage.of(player.getInventory());
        if (portable != null && portable.configured()) summary.put("portable",portable.status(player,false));
        return summary;
    }

    static boolean standable(ServerLevel world, ServerPlayer actor, BlockPos pos) {
        var at = state(world, pos);
        var above = state(world, pos.above());
        var below = state(world, pos.below());
        var area = actor.getDimensions(actor.getPose()).makeBoundingBox(Vec3.atBottomCenterOf(pos));
        return at != null && above != null && below != null && below.isFaceSturdy(world, pos.below(), Direction.UP)
                && at.getFluidState().isEmpty() && above.getFluidState().isEmpty() && world.noCollision(actor, area);
    }

    static boolean spawnClear(ServerLevel world, ServerPlayer actor, Vec3 position) {
        var feet = BlockPos.containing(position);
        var floor = feet.below();
        var support = state(world, floor);
        // A full collision surface (e.g. leaves) can carry a player even if it cannot support attachments.
        if (!SafeExcavation.dry(support) || !Block.isShapeFullBlock(support.getCollisionShape(world, floor))
                || !SafeExcavation.dry(state(world, feet)) || !SafeExcavation.dry(state(world, feet.above()))) return false;
        var box = actor.getDimensions(net.minecraft.world.entity.Pose.STANDING).makeBoundingBox(position);
        return world.noCollision(actor, box) && world.getEntities(actor, box, e -> !e.isSpectator() && e.isAlive()).isEmpty();
    }

    static BlockPos spawnPosition(ServerLevel world, ServerPlayer actor, BlockPos origin, boolean nearOwner) {
        BlockPos best = null;
        double nearest = Double.POSITIVE_INFINITY;
        for (BlockPos candidate : BlockPos.betweenClosed(origin.offset(-3, -8, -3), origin.offset(3, 3, 3))) {
            double distance = candidate.distSqr(origin);
            if (nearOwner && distance < 2 || distance >= nearest || !spawnClear(world, actor, Vec3.atBottomCenterOf(candidate))) continue;
            best = candidate.immutable();
            nearest = distance;
        }
        return best;
    }

    static BlockHitResult contact(ServerPlayer actor, Vec3 eye, BlockPos target) {
        return contact(actor, eye, target, null);
    }

    static BlockHitResult contact(ServerPlayer actor, Vec3 eye, BlockPos target, Direction requiredFace) {
        double range = actor.blockInteractionRange();
        var center = Vec3.atCenterOf(target);
        if (eye.distanceToSqr(center) > (range + .8) * (range + .8)) return null;
        var state = state(actor.level(), target);
        if (state == null) return null;
        var shape = state.getShape(actor.level(), target);
        for (var box : shape.toAabbs()) {
            var boxCenter = box.getCenter().add(target.getX(), target.getY(), target.getZ());
            for (Direction side : Direction.values()) {
                if (requiredFace != null && requiredFace != side) continue;
                var face = boxCenter.add(side.getStepX() * box.getXsize() * .49,
                        side.getStepY() * box.getYsize() * .49, side.getStepZ() * box.getZsize() * .49);
                if (eye.distanceToSqr(face) > range * range || !loadedRay(actor.level(), eye, face)) continue;
                var hit = actor.level().clip(new ClipContext(eye, face, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, actor));
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target)
                        && (requiredFace == null || requiredFace == hit.getDirection())) return hit;
            }
        }
        return null;
    }

    static boolean loadedRay(ServerLevel world, Vec3 from, Vec3 to) {
        var a = BlockPos.containing(from);
        var b = BlockPos.containing(to);
        for (int x = Math.min(a.getX(), b.getX()) >> 4; x <= (Math.max(a.getX(), b.getX()) >> 4); x++) {
            for (int z = Math.min(a.getZ(), b.getZ()) >> 4; z <= (Math.max(a.getZ(), b.getZ()) >> 4); z++) {
                if (world.getChunkSource().getChunkNow(x, z) == null) return false;
            }
        }
        return true;
    }

    /** Scans only loaded chunks, across ticks. Matches and coverage refer to this exact bounding box. */
    static final class Scan {
        private record Match(BlockPos pos, String block, double distance, int itemCount, boolean unknown,
                             Map<String, Integer> items, BlockState observed) {}
        private static final Comparator<Match> MATCH_ORDER = Comparator.comparingDouble(Match::distance)
                .thenComparingInt(m -> m.pos().getY()).thenComparingInt(m -> m.pos().getX()).thenComparingInt(m -> m.pos().getZ());
        private static final int RESULT_LIMIT = 48;
        private static final int ITEM_LIMIT = 16;
        private final Map<BlockPos,Integer> lavaRank=new java.util.HashMap<>();
        private java.util.Iterator<Match> ranking;
        private int capacity=RESULT_LIMIT;
        void preferLavaSources() { capacity=3*RESULT_LIMIT; }

        boolean rankSources(net.minecraft.server.level.ServerPlayer actor) {
            if (capacity==RESULT_LIMIT) return true;
            if (ranking==null) ranking=results.iterator();
            long until=System.nanoTime()+1_500_000L;
            for(int i=0;i<4 && ranking.hasNext();i++){
                var m=ranking.next();
                lavaRank.put(m.pos(),LavaAccess.rank(actor,m.pos()));
                if (System.nanoTime()>=until) break;
            }
            return !ranking.hasNext();
        }
        private final ServerLevel world;
        private final BlockPos min, max, center;
        private final Predicate<BlockState> blockFilter;
        private final Predicate<BlockState> sectionFilter;
        private final Predicate<ItemStack> itemFilter;
        private final boolean containers, filterItems, tally;
        private final Map<String, Object> meta;
        private final long startedAt;
        private final PriorityQueue<Match> results = new PriorityQueue<>(MATCH_ORDER.reversed());
        private final java.util.Set<List<Integer>> missing = new java.util.LinkedHashSet<>();
        private final Map<String, Integer> containerTypes = new java.util.TreeMap<>();
        private final Map<String, Long> itemTotals = new java.util.TreeMap<>();
        private final List<Map<String, Object>> nonEmpty = new java.util.ArrayList<>();
        private int chunkX, sectionY, chunkZ;
        private int x, y, z, lowX, lowY, highX, highY, highZ;
        private int scanned, inspectedCells, skippedSections, matches, unknownInventories, filled;
        private boolean sectionStarted;

        Scan(ServerLevel world, BlockPos min, BlockPos max, BlockPos center, Predicate<BlockState> blockFilter,
             Predicate<ItemStack> itemFilter, boolean containers, boolean filterItems, boolean tally,
             Map<String, Object> meta) {
            this.world = world;
            this.min = min;
            this.max = max;
            this.center = center;
            this.blockFilter = blockFilter; this.itemFilter = itemFilter;
            sectionFilter=containers ? blockFilter.and(BlockState::hasBlockEntity) : blockFilter;
            this.containers = containers;
            this.filterItems = filterItems;
            this.tally = tally;
            this.meta = meta;
            chunkX=min.getX()>>4;
            sectionY=min.getY()>>4;
            chunkZ=min.getZ()>>4;
            startedAt = world.getGameTime();
        }

        boolean tick() {
            long deadline = System.nanoTime() + 2_000_000L;
            int inspected=0;
            while (chunkZ<=(max.getZ()>>4)) {
                var chunk=world.getChunkSource().getChunkNow(chunkX,chunkZ);
                if (chunk==null) {
                    missing.add(List.of(chunkX,chunkZ));
                    nextSection();
                } else {
                    if (!sectionStarted) {
                        startSection();
                        var section=chunk.getSection(world.getSectionIndexFromSectionY(sectionY));
                        if (!section.maybeHas(sectionFilter)) {
                            skippedSections++;
                            scanned+=coveredSectionCells();
                            nextSection();
                            if (System.nanoTime()>=deadline) break;
                            continue;
                        }
                    }
                    while (z<=highZ && inspected<4096) {
                        if (inspected>0 && (inspected&63)==0 && System.nanoTime()>=deadline) return false;
                        scanCell(chunk);
                        inspected++;
                        if (++x<=highX) continue;
                        x=lowX;
                        if (++y<=highY) continue;
                        y=lowY;
                        z++;
                    }
                    if (z<=highZ) return false;
                    nextSection();
                }
                if (inspected>=4096 || System.nanoTime()>=deadline) break;
            }
            return chunkZ>(max.getZ()>>4);
        }

        private void startSection() {
            lowX=Math.max(min.getX(),chunkX<<4); highX=Math.min(max.getX(),(chunkX<<4)+15);
            lowY=Math.max(min.getY(),sectionY<<4); highY=Math.min(max.getY(),(sectionY<<4)+15);
            x=lowX; y=lowY;
            z=Math.max(min.getZ(),chunkZ<<4); highZ=Math.min(max.getZ(),(chunkZ<<4)+15);
            sectionStarted=true;
        }

        private int coveredSectionCells() {
            var border=world.getWorldBorder();
            if (border.isWithinBounds(new BlockPos(lowX,lowY,z)) && border.isWithinBounds(new BlockPos(highX,highY,highZ))) {
                return (highX-lowX+1)*(highY-lowY+1)*(highZ-z+1);
            }
            int columns=0;
            var pos=new BlockPos.MutableBlockPos();
            for (int xx=lowX;xx<=highX;xx++) for (int zz=z;zz<=highZ;zz++) {
                if (border.isWithinBounds(pos.set(xx,lowY,zz))) columns++;
            }
            return columns*(highY-lowY+1);
        }

        private void nextSection() {
            sectionStarted=false;
            if (++chunkX<=(max.getX()>>4)) return;
            chunkX=min.getX()>>4;
            if (++sectionY<=(max.getY()>>4)) return;
            sectionY=min.getY()>>4;
            chunkZ++;
        }

        private void scanCell(net.minecraft.world.level.chunk.LevelChunk chunk) {
            var pos = new BlockPos(x, y, z);
            if (!world.getWorldBorder().isWithinBounds(pos)) return;
            scanned++;
            inspectedCells++;
            var state = chunk.getBlockState(pos);
            if (!blockFilter.test(state)) return;
            String block = id(state);
            int count = 0;
            boolean unknown = false;
            Map<String, Integer> items = Map.of();
            if (containers) {
                if (!state.hasBlockEntity() || !MachineAccess.permitted(world,pos,"read") || !(chunk.getBlockEntity(pos) instanceof Container inventory)) return;
                if (inventory instanceof RandomizableContainerBlockEntity random && random.getLootTable() != null) {
                    unknownInventories++;
                    if (filterItems) return;
                    unknown = true;
                } else {
                    var contents = new java.util.TreeMap<String, Integer>();
                    for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                        var stack = inventory.getItem(slot);
                        if (stack.isEmpty() || !itemFilter.test(stack)) continue;
                        count += stack.getCount();
                        String kind = item(stack);
                        itemTotals.merge(kind, (long) stack.getCount(), Long::sum);
                        contents.merge(kind, stack.getCount(), Integer::sum);
                    }
                    if (filterItems && count == 0) return;
                    if (!contents.isEmpty()) {
                        filled++;
                        items = limit(contents);
                        if (nonEmpty.size() < RESULT_LIMIT) {
                            var entry = new LinkedHashMap<String, Object>();
                            entry.put("position", coords(pos));
                            entry.put("block", block);
                            entry.put("items", items);
                            nonEmpty.add(entry);
                        }
                    }
                }
                containerTypes.merge(block, 1, Integer::sum);
            }
            matches++;
            var match = new Match(pos.immutable(), block, pos.distSqr(center), count, unknown, items,state);
            if (results.size() < capacity) results.add(match);
            else if (MATCH_ORDER.compare(match, results.element()) < 0) { results.remove(); results.add(match); }
        }

        private static Map<String, Integer> limit(java.util.TreeMap<String, Integer> contents) {
            if (contents.size() <= ITEM_LIMIT) return contents;
            var limited = new java.util.TreeMap<String, Integer>();
            contents.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(ITEM_LIMIT).forEach(entry -> limited.put(entry.getKey(), entry.getValue()));
            return limited;
        }

        Map<String, Object> result() { return result(RESULT_LIMIT); }

        Map<String, Object> result(int limit) {
            int volume = (max.getX() - min.getX() + 1) * (max.getY() - min.getY() + 1) * (max.getZ() - min.getZ() + 1);
            var reply = new LinkedHashMap<String, Object>();
            reply.put("dimension", dimension(world));
            reply.put("min", coords(min)); reply.put("max", coords(max));
            reply.put("fromGameTime", startedAt); reply.put("throughGameTime", world.getGameTime());
            reply.put("scannedCells", scanned); reply.put("requestedCells", volume);
            reply.put("inspectedCells",inspectedCells); reply.put("paletteSkippedSections",skippedSections);
            reply.put("scanComplete", scanned == volume); reply.put("unloadedChunks", List.copyOf(missing));
            reply.put("matched", matches);
            reply.put("evidenceKind",containers?"container_observation":"world_observation");
            if (meta != null) reply.put("group", meta);
            if (!tally) {
                reply.put("truncated", matches > Math.min(limit,results.size()));
                var order=lavaRank.isEmpty()?MATCH_ORDER:
                        Comparator.comparingInt((Match m)->lavaRank.get(m.pos())).thenComparing(MATCH_ORDER);
                reply.put("results", results.stream().sorted(order).limit(limit).map(m -> {
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("position", coords(m.pos()));
                    entry.put("block", m.block());
                    if (lavaRank.containsKey(m.pos())) entry.put("access",switch(lavaRank.get(m.pos())) {
                        case 0 -> "DIRECT";
                        case 1 -> "POSSIBLE_STANCE";
                        case 3 -> "RECENT_FAILURE";
                        default -> "UNCONFIRMED";
                    });
                    if(!containers){
                        var props=properties(m.observed());
                        if(!props.isEmpty())entry.put("properties",props);
                        var fluid=m.observed().getFluidState();
                        if(!fluid.isEmpty())entry.put("fluidSource",fluid.isSource());
                    }
                    if (containers) {
                        entry.put("matchingItems", m.itemCount());
                        entry.put("inventoryKnown", !m.unknown());
                        if (!m.items().isEmpty()) entry.put("items", m.items());
                    }
                    return entry;
                }).toList());
            }
            if (containers) {
                reply.put("countingUnit", "container_block_entity");
                reply.put("containerTypes", containerTypes);
                reply.put("itemTotals", itemTotals);
                reply.put("itemTotalsScope", filterItems ? "containers_with_matching_items" : "all_matched_containers");
                reply.put("nonEmptyContainers", filled);
                reply.put("unknownInventories", unknownInventories);
                if (tally) {
                    reply.put("nonEmpty", nonEmpty);
                    reply.put("nonEmptyTruncated", filled > nonEmpty.size());
                }
            }
            return reply;
        }

        BlockPos nearest() {
            var match=results.stream().min(MATCH_ORDER).orElse(null);
            return match==null?null:match.pos();
        }

        List<BlockPos> positions() {
            return results.stream().sorted(MATCH_ORDER).map(Match::pos).toList();
        }
    }
}
