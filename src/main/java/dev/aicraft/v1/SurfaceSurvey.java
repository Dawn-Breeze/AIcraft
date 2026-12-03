package dev.aicraft.v1;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/** Four-connected cross section at a chosen Y. Coverage includes the boundary check. */
final class SurfaceSurvey implements Work {
    private final ServerLevel world;
    private final BlockPos origin;
    private final int radius;
    private final Predicate<BlockState> filter;
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final HashSet<BlockPos> seen = new HashSet<>();
    private final Map<String,Integer> materials = new TreeMap<>();
    private final long started;
    private int minX, maxX, minZ, maxZ, measured, unavailable;
    private boolean rangeLimited;

    SurfaceSurvey(ServerLevel world, BlockPos origin, int radius, Predicate<BlockState> filter) {
        this.world = world;
        this.origin = origin;
        this.radius = radius;
        this.filter = filter;
        started = world.getGameTime();
        minX = maxX = origin.getX();
        minZ = maxZ = origin.getZ();
        queue.add(origin);
        seen.add(origin);
    }

    public Receipt tick() {
        for (int i = 0; i < 256 && !queue.isEmpty(); i++) {
            BlockPos p = queue.removeFirst();
            var state = WorldAccess.state(world, p);
            if (state == null) {
                if (p.equals(origin)) return Receipt.blocked("ORIGIN_UNAVAILABLE");
                unavailable++;
                continue;
            }
            if (!filter.test(state) || state.getCollisionShape(world, p).isEmpty()) {
                if (p.equals(origin)) return Receipt.blocked("ORIGIN_NOT_MATCHING_SOLID_BLOCK");
                continue;
            }
            if (Math.abs(p.getX()-origin.getX()) > radius || Math.abs(p.getZ()-origin.getZ()) > radius) {
                rangeLimited = true;
                continue;
            }
            measured++;
            materials.merge(WorldAccess.id(state),1,Integer::sum);
            minX = Math.min(minX,p.getX()); maxX = Math.max(maxX,p.getX());
            minZ = Math.min(minZ,p.getZ()); maxZ = Math.max(maxZ,p.getZ());
            for (var dir : Direction.Plane.HORIZONTAL) {
                BlockPos neighbor = p.relative(dir);
                if (seen.add(neighbor)) queue.addLast(neighbor);
            }
        }
        if (!queue.isEmpty()) return null;
        var result = new LinkedHashMap<String,Object>();
        result.put("dimension",WorldAccess.dimension(world));
        result.put("position",WorldAccess.coords(origin));
        result.put("rule","same Y, four-connected blocks with nonempty collision shape, including covered blocks");
        result.put("fromGameTime",started);
        result.put("throughGameTime",world.getGameTime());
        result.put("min",WorldAccess.coords(new BlockPos(minX,origin.getY(),minZ)));
        result.put("max",WorldAccess.coords(new BlockPos(maxX,origin.getY(),maxZ)));
        result.put("spanX",maxX-minX+1);
        result.put("spanZ",maxZ-minZ+1);
        result.put("observedCells",measured);
        result.put("materials",materials);
        result.put("scanComplete",!rangeLimited && unavailable==0);
        result.put("rangeLimited",rangeLimited);
        result.put("unavailableBoundaryCells",unavailable);
        return Receipt.verified(result);
    }
}
