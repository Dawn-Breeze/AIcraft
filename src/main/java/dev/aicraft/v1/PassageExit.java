package dev.aicraft.v1;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/** Follows confirmed stairs in reverse without editing blocks. */
final class PassageExit implements Work {
    private final RobotBody body;
    private final ServerPlayer actor;
    private final BlockPos destination;
    private final RouteChunkWindow window;
    private final Set<ExcavationPassages.Connection> blocked=new HashSet<>();
    private List<BlockPos> path;
    private Navigation walking;
    private BlockPos from;
    private int index, steps, waited;

    static PassageExit find(RobotBody body,BlockPos destination) {
        var path=body.excavationPassages().retreat(body.player(),destination,Set.of());
        return path.isEmpty()?null:new PassageExit(body,destination,path);
    }

    private PassageExit(RobotBody body,BlockPos destination,List<BlockPos> path) {
        this.body=body;
        actor=body.player();
        this.destination=destination;
        this.path=path;
        window=new RouteChunkWindow(actor.level());
    }

    @Override public Receipt tick() {
        if (body.player()!=actor) return Receipt.blocked("BODY_CHANGED",progress());
        if (index==path.size())
            return ExcavationPassages.openExit(actor.level(),actor.blockPosition()) && actor.onGround()
                    ? Receipt.verified(progress()) : reroute();
        var target=path.get(index);
        if (walking==null) {
            from=actor.blockPosition().immutable();
            var chunks=new LinkedHashSet<ChunkPos>();
            for (int i=index;i<Math.min(index+12,path.size());i++) RouteChunkWindow.area(chunks,path.get(i),0);
            if (!window.update(chunks,4)) return ++waited<120 ? null : reroute();
            if (!SafeExcavation.safeStanding(actor.level(),actor,target)) return reroute();
            walking=new Navigation(body,target,Navigation.Mode.FEET,null).traversalOnly();
        }
        var result=walking.tick();
        if (result==null && ++waited<120) return null;
        walking.cancel();
        walking=null;
        if (result==null || !result.state().equals("verified")) return reroute();
        index++;
        steps++;
        waited=0;
        return null;
    }

    private Receipt reroute() {
        if (index<path.size()) blocked.add(new ExcavationPassages.Connection(from,path.get(index)));
        if (blocked.size()<=8) {
            path=body.excavationPassages().retreat(actor,destination,blocked);
            index=0;
            waited=0;
            if (!path.isEmpty()) return null;
        }
        return steps==0 ? Receipt.blocked("PASSAGE_EXIT_BLOCKED",progress())
                : Receipt.partial("PASSAGE_EXIT_BLOCKED",progress());
    }

    @Override public Map<String,Object> progress() {
        return Map.of("steps",steps,"remaining",path.size()-index,"feet",WorldAccess.coords(actor.blockPosition()),
                "reroutes",blocked.size(),"tickets",window.progress());
    }

    @Override public void cancel() {
        if (walking!=null) walking.cancel();
        window.close();
        body.stop();
    }
}
