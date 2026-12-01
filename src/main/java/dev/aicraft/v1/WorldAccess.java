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
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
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

    static Map<String, Object> block(ServerLevel world, BlockPos pos) {
        var result = new LinkedHashMap<String, Object>();
        result.put("position", coords(pos));
        result.put("dimension", dimension(world));
        result.put("gameTime", world.getGameTime());
        var state = state(world, pos);
        result.put("loaded", state != null);
        if (state != null) {
            result.put("block", id(state));
            result.put("state", state.toString());
            var chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk.getBlockEntity(pos) instanceof Container container) {
                if (container instanceof RandomizableContainerBlockEntity randomized && randomized.getLootTable() != null) {
                    result.put("inventory", Map.of("status", "UNOPENED_LOOT"));
                } else {
                    result.put("inventory", inventory(world, container));
                }
            }
        }
        return result;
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
        summary.put("food", player.getFoodData().getFoodLevel());
        summary.put("grounded", player.onGround());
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

    static BlockPos spawnPosition(ServerPlayer owner) {
        BlockPos best = null;
        double nearest = Double.POSITIVE_INFINITY;
        var origin = owner.blockPosition();
        for (BlockPos candidate : BlockPos.betweenClosed(origin.offset(-3, -1, -3), origin.offset(3, 1, 3))) {
            double distance = candidate.distSqr(origin);
            if (distance < 2 || distance >= nearest || !standable(owner.level(), owner, candidate)) continue;
            var box = new AABB(candidate);
            if (!owner.level().getEntities(owner, box).isEmpty()) continue;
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
        for (Direction side : Direction.values()) {
            if (requiredFace != null && requiredFace != side) continue;
            var face = center.add(Vec3.atLowerCornerOf(side.getUnitVec3i()).scale(.49));
            if (eye.distanceToSqr(face) > range * range) continue;
            if (!loadedRay(actor.level(), eye, face)) continue;
            var hit = actor.level().clip(new ClipContext(eye, face, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, actor));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target)
                    && (requiredFace == null || requiredFace == hit.getDirection())) return hit;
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
                             Map<String, Integer> items) {}
        private static final Comparator<Match> MATCH_ORDER = Comparator.comparingDouble(Match::distance)
                .thenComparingInt(m -> m.pos().getY()).thenComparingInt(m -> m.pos().getX()).thenComparingInt(m -> m.pos().getZ());
        private static final int RESULT_LIMIT = 48;
        private static final int ITEM_LIMIT = 16;
        private final ServerLevel world;
        private final BlockPos min, max, center;
        private final Predicate<BlockState> blockFilter;
        private final Predicate<ItemStack> itemFilter;
        private final boolean containers, filterItems, tally;
        private final Map<String, Object> meta;
        private final long startedAt;
        private final PriorityQueue<Match> results = new PriorityQueue<>(MATCH_ORDER.reversed());
        private final java.util.Set<List<Integer>> missing = new java.util.LinkedHashSet<>();
        private final Map<String, Integer> containerTypes = new java.util.TreeMap<>();
        private final Map<String, Long> itemTotals = new java.util.TreeMap<>();
        private final List<Map<String, Object>> nonEmpty = new java.util.ArrayList<>();
        private int x, y, z, scanned, matches, unknownInventories, filled;

        Scan(ServerLevel world, BlockPos min, BlockPos max, BlockPos center, Predicate<BlockState> blockFilter,
             Predicate<ItemStack> itemFilter, boolean containers, boolean filterItems, boolean tally,
             Map<String, Object> meta) {
            this.world = world;
            this.min = min;
            this.max = max;
            this.center = center;
            this.blockFilter = blockFilter; this.itemFilter = itemFilter;
            this.containers = containers;
            this.filterItems = filterItems;
            this.tally = tally;
            this.meta = meta;
            x = min.getX(); y = min.getY(); z = min.getZ();
            startedAt = world.getGameTime();
        }

        boolean tick() {
            long deadline = System.nanoTime() + 2_000_000L;
            for (int i = 0; i < 4096 && z <= max.getZ(); i++) {
                if (i > 0 && (i & 63) == 0 && System.nanoTime() >= deadline) break;
                scanCell();
                if (++x <= max.getX()) continue;
                x = min.getX();
                if (++y <= max.getY()) continue;
                y = min.getY();
                z++;
            }
            return z > max.getZ();
        }

        private void scanCell() {
            var chunk = world.getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (chunk == null) { missing.add(List.of(x >> 4, z >> 4)); return; }
            var pos = new BlockPos(x, y, z);
            if (!world.getWorldBorder().isWithinBounds(pos)) return;
            scanned++;
            var state = chunk.getBlockState(pos);
            if (!blockFilter.test(state)) return;
            String block = id(state);
            int count = 0;
            boolean unknown = false;
            Map<String, Integer> items = Map.of();
            if (containers) {
                if (!state.hasBlockEntity() || !(chunk.getBlockEntity(pos) instanceof Container inventory)) return;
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
            var match = new Match(pos, block, pos.distSqr(center), count, unknown, items);
            if (results.size() < RESULT_LIMIT) results.add(match);
            else if (MATCH_ORDER.compare(match, results.element()) < 0) { results.remove(); results.add(match); }
        }

        private static Map<String, Integer> limit(java.util.TreeMap<String, Integer> contents) {
            if (contents.size() <= ITEM_LIMIT) return contents;
            var limited = new java.util.TreeMap<String, Integer>();
            contents.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(ITEM_LIMIT).forEach(entry -> limited.put(entry.getKey(), entry.getValue()));
            return limited;
        }

        Map<String, Object> result() {
            int volume = (max.getX() - min.getX() + 1) * (max.getY() - min.getY() + 1) * (max.getZ() - min.getZ() + 1);
            var reply = new LinkedHashMap<String, Object>();
            reply.put("dimension", dimension(world));
            reply.put("min", coords(min)); reply.put("max", coords(max));
            reply.put("fromGameTime", startedAt); reply.put("throughGameTime", world.getGameTime());
            reply.put("scannedCells", scanned); reply.put("requestedCells", volume);
            reply.put("scanComplete", scanned == volume); reply.put("unloadedChunks", List.copyOf(missing));
            reply.put("matched", matches);
            if (meta != null) reply.put("group", meta);
            if (!tally) {
                reply.put("truncated", matches > results.size());
                reply.put("results", results.stream().sorted(MATCH_ORDER).map(m -> {
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("position", coords(m.pos()));
                    entry.put("block", m.block());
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
    }
}
