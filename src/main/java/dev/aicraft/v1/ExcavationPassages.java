package dev.aicraft.v1;

import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/** Confirmed excavation foot cells. Callers still verify their live support and clearance. */
final class ExcavationPassages {
    private static final int MAX_FOOT_CELLS=2048;
    private final Map<ServerLevel,LinkedHashSet<BlockPos>> byWorld=new IdentityHashMap<>();

    boolean contains(ServerLevel world,BlockPos feet) {
        var cells=byWorld.get(world);
        return cells!=null && cells.contains(feet);
    }

    void confirm(ServerLevel world,BlockPos from,BlockPos to) {
        var cells=byWorld.computeIfAbsent(world,ignored->new LinkedHashSet<>());
        cells.addLast(from.immutable());
        cells.addLast(to.immutable());
        while (cells.size()>MAX_FOOT_CELLS) cells.removeFirst();
    }
}
