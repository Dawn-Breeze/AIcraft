package dev.aicraft.v1;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;

final class LavaAccess {
    private static final long FAILURE_WINDOW_NANOS = 180_000_000_000L;
    private static final int MAX_FAILURES_PER_WORLD = 16;
    private static final int MAX_ALTERNATIVES = 6, MAX_CANDIDATES = 24;
    private static final int HORIZONTAL_RADIUS = 8;
    private static final int MAX_CONTACT_PROBES = 2;
    private static final Object FAILURE_LOCK = new Object();

    private static final Map<ServerPlayer, Map<ResourceKey<Level>, Recent>> FAILURES = new WeakHashMap<>();

    private static final int[][] FLOW_OFFSETS = {
            {1, 0},
            {-1, 0},
            {0, 1},
            {0, -1}
    };

    private static final int[][] STANDING_OFFSETS = {
            {1, 0, 0},
            {-1, 0, 0},
            {0, 0, 1},
            {0, 0, -1},
            {1, -1, 0},
            {-1, -1, 0},
            {0, -1, 1},
            {0, -1, -1},
            {1, 0, 1},
            {1, 0, -1},
            {-1, 0, 1},
            {-1, 0, -1},
            {1, 1, 0},
            {-1, 1, 0},
            {0, 1, 1},
            {0, 1, -1}
    };

    private LavaAccess() {
    }

    static void failed(ServerPlayer actor, BlockPos source) {
        if (actor == null || source == null) {
            return;
        }
        var level = actor.level();
        if (level == null) {
            return;
        }

        ResourceKey<Level> world = level.dimension();
        synchronized (FAILURE_LOCK) {
            long now = System.nanoTime();
            Map<ResourceKey<Level>, Recent> worlds = FAILURES.computeIfAbsent(actor, ignored -> new HashMap<>());
            Recent recent = worlds.computeIfAbsent(world, ignored -> new Recent());
            recent.prune(now);
            recent.sources.remove(source);
            recent.sources.put(source.immutable(), now);
            recent.trim(MAX_FAILURES_PER_WORLD);
        }
    }

    static List<BlockPos> alternatives(ServerPlayer actor, BlockPos source) {
        if (actor == null || source == null) {
            return new ArrayList<>();
        }
        var level = actor.level();
        if (level == null || !isLava(WorldAccess.state(level, source))) {
            return new ArrayList<>();
        }

        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Set<BlockPos> visited = new HashSet<>();
        queue.addLast(source);
        visited.add(source);

        List<BlockPos> found = new ArrayList<>(MAX_ALTERNATIVES);
        while (!queue.isEmpty() && found.size() < MAX_CANDIDATES) {
            BlockPos current = queue.removeFirst();
            for (int[] offset : FLOW_OFFSETS) {
                BlockPos next = current.offset(offset[0], 0, offset[1]);
                if (!withinHorizontalRange(source, next) || !visited.add(next)) {
                    continue;
                }

                BlockState state = WorldAccess.state(level, next);
                if (!isLava(state)) {
                    continue;
                }
                queue.addLast(next);
                if (!isLavaSource(state)
                        || !level.getWorldBorder().isWithinBounds(next) || !level.mayInteract(actor,next)
                        || recentlyFailed(actor, next)
                        || !WorldGuard.risk(level, next).isEmpty()) {
                    continue;
                }

                found.add(next);
                if (found.size() >= MAX_CANDIDATES) {
                    break;
                }
            }
        }

        if (found.isEmpty()) {
            return new ArrayList<>();
        }

        List<Ranked> ranked = new ArrayList<>(found.size());
        for (BlockPos alternative : found) {
            ranked.add(new Ranked(alternative, rank(actor, alternative)));
        }
        ranked.sort(
                Comparator.comparingInt(Ranked::rank)
                        .thenComparingLong(entry -> horizontalDistanceSquared(source, entry.position()))
                        .thenComparingInt(entry -> entry.position().getX())
                        .thenComparingInt(entry -> entry.position().getZ())
        );

        List<BlockPos> result = new ArrayList<>(ranked.size());
        for (Ranked entry : ranked) {
            result.add(entry.position());
            if (result.size()==MAX_ALTERNATIVES) break;
        }
        return result;
    }

    static int rank(ServerPlayer actor, BlockPos position) {
        if (actor == null || position == null) {
            return 2;
        }
        var level = actor.level();
        if (level == null || !isLavaSource(WorldAccess.state(level, position))) {
            return 2;
        }
        if (!level.mayInteract(actor,position) || !level.getWorldBorder().isWithinBounds(position) || !WorldGuard.risk(level, position).isEmpty()) {
            return 2;
        }
        if (PlayerUse.sourceContact(actor, position, actor.getEyePosition()) != null) {
            return 0;
        }
        if (recentlyFailed(actor,position)) return 3;
        return hasSafeContact(actor, position) ? 1 : 2;
    }

    private static boolean hasSafeContact(ServerPlayer actor, BlockPos source) {
        var level = actor.level();
        if (level == null) {
            return false;
        }

        Vec3 eyeOffset = actor.getEyePosition().subtract(actor.position());
        BlockPos currentFeet = actor.blockPosition();
        int contactProbes = 0;

        for (int[] offset : STANDING_OFFSETS) {
            BlockPos feet = source.offset(offset[0], offset[1], offset[2]);
            if (feet.equals(currentFeet) || !SafeExcavation.safeStanding(level, actor, feet)) {
                continue;
            }

            Vec3 standingEye = new Vec3(
                    feet.getX() + 0.5,
                    feet.getY() + eyeOffset.y,
                    feet.getZ() + 0.5
            );
            contactProbes += 1;
            if (PlayerUse.sourceContact(actor, source, standingEye) != null) {
                return true;
            }
            if (contactProbes >= MAX_CONTACT_PROBES) {
                break;
            }
        }
        return false;
    }

    private static boolean recentlyFailed(ServerPlayer actor, BlockPos source) {
        if (actor == null || source == null) {
            return false;
        }
        var level = actor.level();
        if (level == null) {
            return false;
        }

        ResourceKey<Level> world = level.dimension();
        synchronized (FAILURE_LOCK) {
            long now = System.nanoTime();
            Map<ResourceKey<Level>, Recent> worlds = FAILURES.get(actor);
            if (worlds == null) {
                return false;
            }

            Recent recent = worlds.get(world);
            if (recent == null) {
                return false;
            }

            recent.prune(now);
            if (recent.sources.isEmpty()) {
                worlds.remove(world);
                return false;
            }
            return recent.sources.containsKey(source);
        }
    }

    private static boolean isLava(BlockState state) {
        return state != null && state.is(net.minecraft.world.level.block.Blocks.LAVA) && state.getFluidState().is(FluidTags.LAVA);
    }

    private static boolean isLavaSource(BlockState state) {
        if (!isLava(state)) {
            return false;
        }
        return state.getFluidState().isSource();
    }

    private static boolean withinHorizontalRange(BlockPos origin, BlockPos candidate) {
        long deltaX = (long) candidate.getX() - origin.getX();
        long deltaZ = (long) candidate.getZ() - origin.getZ();
        return deltaX*deltaX+deltaZ*deltaZ<=HORIZONTAL_RADIUS*HORIZONTAL_RADIUS;
    }

    private static long horizontalDistanceSquared(BlockPos origin, BlockPos candidate) {
        long deltaX = (long) candidate.getX() - origin.getX();
        long deltaZ = (long) candidate.getZ() - origin.getZ();
        return deltaX * deltaX + deltaZ * deltaZ;
    }

    private static final class Recent {
        private final LinkedHashMap<BlockPos, Long> sources = new LinkedHashMap<>();

        private void prune(long now) {
            Iterator<Map.Entry<BlockPos, Long>> iterator = sources.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<BlockPos, Long> entry = iterator.next();
                if (now - entry.getValue() < FAILURE_WINDOW_NANOS) {
                    break;
                }
                iterator.remove();
            }
        }

        private void trim(int limit) {
            Iterator<BlockPos> iterator = sources.keySet().iterator();
            while (sources.size() > limit && iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }
    }

    private record Ranked(BlockPos position, int rank) {
    }
}
