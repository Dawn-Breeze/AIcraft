package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** One nether portal leg, including vanilla cooldown and exit clearance. */
final class PortalCrossing implements Work {
    private final RobotBody body;
    private final BlockPos entrance;
    private final ServerLevel source;
    private final PortalTransit.Arrival previous;
    private PortalTransit.Arrival arrival;
    private Navigation navigation;
    private List<BlockPos> alternatives = List.of();
    private String phase="approaching";
    private int ticks, exitStarted;
    private int cooldown, cooldownStalled, cooldownDeadline;

    PortalCrossing(RobotBody body, BlockPos entrance) {
        this.body=body;
        this.entrance=entrance;
        source=body.player().level();
        previous=body.latestPortal();
    }

    PortalCrossing(RobotBody body, PortalTransit.Arrival arrival) {
        this.body=body;
        this.arrival=arrival;
        entrance=arrival.departure().entry();
        source=arrival.departure().world();
        previous=arrival;
        phase="clearing_exit";
        alternatives=clearance(body.player());
    }

    static Work nearest(RobotBody body) {
        var actor=body.player();
        var world=actor.level();
        var feet=actor.blockPosition();
        var min=new BlockPos(feet.getX()-24,Math.max(world.getMinY(),feet.getY()-10),feet.getZ()-24);
        var max=new BlockPos(feet.getX()+24,Math.min(world.getMaxY(),feet.getY()+10),feet.getZ()+24);
        var scan=new WorldAccess.Scan(world,min,max,feet,state->state.is(Blocks.NETHER_PORTAL),
                item->true,false,false,false,null);
        return new Work() {
            private PortalCrossing crossing;
            @Override public Receipt tick() {
                if (crossing!=null) return crossing.tick();
                if (min.getY()>max.getY()) return Receipt.blocked("HEIGHT_OUTSIDE_DIMENSION");
                if (!scan.tick()) return null;
                var door=scan.nearest();
                if (door==null) return Receipt.blocked("NO_NEARBY_PORTAL",scan.result());
                crossing=new PortalCrossing(body,door);
                return crossing.tick();
            }
            @Override public boolean allowsTransit(String dimension) { return crossing!=null && crossing.allowsTransit(dimension); }
            @Override public boolean yieldForDefense() { return crossing==null || crossing.yieldForDefense(); }
            @Override public void cancel() { if (crossing!=null) crossing.cancel(); }
            @Override public Object progress() { return crossing==null?Map.of("phase","finding_nearby_portal"):crossing.progress(); }
        };
    }

    @Override public Receipt tick() {
        var actor=body.player();
        ticks++;
        if (arrival==null && body.latestPortal()!=previous) {
            arrival=body.latestPortal();
            clearNavigation();
            exitStarted=ticks;
            phase="clearing_exit";
            alternatives=clearance(actor);
        }
        if (arrival!=null) {
            if (actor.onGround() && safe(actor,actor.blockPosition()) && !touchesPortal(actor,actor.getBoundingBox().inflate(.2,0,.2))) {
                phase="arrived";
                var departure=arrival.departure();
                boolean correct=departure.world()==source && departure.mode().equals("nether")
                        && samePortal(source,entrance,departure.entry());
                return correct?Receipt.verified(progress()):Receipt.partial("PORTAL_ENTRY_CHANGED",progress());
            }
            return advanceClearance("PORTAL_EXIT_BLOCKED",exitStarted+400);
        }
        var block=WorldAccess.state(source,entrance);
        if (block==null) return Receipt.blocked("PORTAL_UNLOADED",progress());
        if (!block.is(Blocks.NETHER_PORTAL)) return Receipt.blocked("PORTAL_BLOCK_CHANGED",progress());
        if (ticks>1800) return Receipt.blocked("PORTAL_TRANSITION_TIMEOUT",progress());
        if (actor.isOnPortalCooldown()) {
            if (!phase.equals("cooldown")) {
                clearNavigation();
                phase="cooldown";
                alternatives=clearance(actor);
                cooldownStalled=0;
                cooldown=actor.getPortalCooldown();
                cooldownDeadline=ticks+Math.max(160,cooldown+80);
            }
            int now=actor.getPortalCooldown();
            cooldownStalled=now<cooldown ? 0 : cooldownStalled+1;
            cooldown=now;
            if (inside(actor) || navigation!=null || cooldownStalled>=8)
                return advanceClearance("PORTAL_COOLDOWN_EXIT_BLOCKED",cooldownDeadline);
            return ticks>cooldownDeadline?Receipt.blocked("PORTAL_COOLDOWN_STALLED",progress()):null;
        }
        if (phase.equals("cooldown")) {
            clearNavigation();
            phase="approaching";
        }
        if (inside(actor) && samePortal(source,entrance,nearbyPortal(source,actor.blockPosition()))) {
            clearNavigation();
            body.stop();
            phase="waiting_transit";
            return null;
        }
        if (navigation==null) {
            var target=entryFeet(actor,entrance);
            if (target==null) return Receipt.blocked("PORTAL_ENTRY_NOT_STANDABLE",progress());
            navigation=new Navigation(body,target,Navigation.Mode.FEET,null).traversalOnly();
        }
        var result=navigation.tick();
        if (result!=null && !result.state().equals("verified")) return Receipt.blocked(result.code(),progress());
        return null;
    }

    private Receipt advanceClearance(String code,int deadline) {
        if (ticks>deadline) return Receipt.partial(code,progress());
        if (navigation==null) {
            if (alternatives.isEmpty()) {
                if (ticks%20!=0) return null;
                alternatives=clearance(body.player());
                if (alternatives.isEmpty()) return null;
            }
            navigation=new Navigation(body,alternatives.getFirst(),Navigation.Mode.FEET,null).traversalOnly();
            alternatives=alternatives.subList(1,alternatives.size());
        }
        var step=navigation.tick();
        if (step!=null) clearNavigation();
        return null;
    }

    private static List<BlockPos> clearance(ServerPlayer actor) {
        var origin=actor.blockPosition();
        var result=new ArrayList<BlockPos>();
        for (var pos:BlockPos.betweenClosed(origin.offset(-5,-2,-5),origin.offset(5,2,5))) {
            var feet=actor.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.atBottomCenterOf(pos)).inflate(.65,0,.65);
            if (pos.distSqr(origin)>=2 && safe(actor,pos) && !touchesPortal(actor,feet)) result.add(pos.immutable());
        }
        return result.stream().sorted(Comparator.comparingDouble(origin::distSqr)).limit(10).toList();
    }

    static boolean safe(ServerPlayer actor,BlockPos pos) {
        return safe(actor.level(),actor,pos);
    }

    static boolean safe(ServerLevel world,ServerPlayer actor,BlockPos pos) {
        var support=WorldAccess.state(world,pos.below());
        return support!=null && !support.is(Blocks.MAGMA_BLOCK) && !support.is(Blocks.CAMPFIRE)
                && !support.is(Blocks.SOUL_CAMPFIRE) && !portalCell(world,pos)
                && !portalCell(world,pos.above()) && WorldAccess.standable(world,actor,pos);
    }

    static BlockPos approachStand(ServerLevel world,ServerPlayer actor,BlockPos portal) {
        var root=canonical(world,portal);
        BlockPos best=null;
        double score=Double.POSITIVE_INFINITY;
        for (var pos:BlockPos.betweenClosed(root.offset(-4,-1,-4),root.offset(4,1,4))) {
            double distance=pos.distSqr(root);
            if (distance<score && distance>0 && safe(world,actor,pos)) {
                best=pos.immutable();
                score=distance;
            }
        }
        return best;
    }

    private static boolean portalCell(ServerLevel world,BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return state!=null && (state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY));
    }

    static boolean inside(ServerPlayer actor) {
        return touchesPortal(actor,actor.getBoundingBox());
    }

    private static boolean touchesPortal(ServerPlayer actor,AABB box) {
        var world=actor.level();
        var min=BlockPos.containing(box.minX,box.minY,box.minZ);
        var max=BlockPos.containing(box.maxX,box.maxY,box.maxZ);
        for (var pos:BlockPos.betweenClosed(min,max)) {
            var state=WorldAccess.state(world,pos);
            if (state!=null && (state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY))
                    && state.getEntityInsideCollisionShape(world,pos,actor).toAabbs().stream()
                            .anyMatch(shape->box.intersects(shape.move(pos)))) return true;
        }
        return false;
    }

    private static BlockPos entryFeet(ServerPlayer actor,BlockPos entry) {
        var world=actor.level();
        BlockPos root=canonical(world,entry);
        var state=WorldAccess.state(world,root);
        if (state==null || !state.is(Blocks.NETHER_PORTAL)) return null;
        var along=state.getValue(NetherPortalBlock.AXIS)==Direction.Axis.X?Direction.EAST:Direction.SOUTH;
        BlockPos best=null;
        for (int i=0;i<21;i++) {
            var cell=root.relative(along,i);
            var cellState=WorldAccess.state(world,cell);
            if (cellState==null || !cellState.is(Blocks.NETHER_PORTAL)) break;
            if (WorldAccess.standable(world,actor,cell) && (best==null || actor.blockPosition().distSqr(cell)<actor.blockPosition().distSqr(best))) best=cell;
        }
        return best;
    }

    static BlockPos nearbyPortal(ServerLevel world,BlockPos feet) {
        if (isNether(world,feet)) return feet;
        if (isNether(world,feet.above())) return feet.above();
        BlockPos best=null;
        double distance=Double.POSITIVE_INFINITY;
        boolean ambiguous=false;
        for (var pos:BlockPos.betweenClosed(feet.offset(-2,-2,-2),feet.offset(2,2,2))) {
            double d=pos.distSqr(feet);
            if (d>distance || !isNether(world,pos)) continue;
            var root=canonical(world,pos);
            if (d<distance) { best=root; distance=d; ambiguous=false; }
            else if (!root.equals(best)) ambiguous=true;
        }
        return ambiguous?null:best;
    }

    private static boolean isNether(ServerLevel world,BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return state!=null && state.is(Blocks.NETHER_PORTAL);
    }

    static BlockPos canonical(ServerLevel world,BlockPos portal) {
        var initial=WorldAccess.state(world,portal);
        if (initial==null || !initial.is(Blocks.NETHER_PORTAL)) return portal.immutable();
        Direction negative=initial.getValue(NetherPortalBlock.AXIS)==Direction.Axis.X?Direction.WEST:Direction.NORTH;
        var root=portal.immutable();
        for (int i=0;i<21 && WorldAccess.state(world,root.below())==initial;i++) root=root.below();
        for (int i=0;i<21 && WorldAccess.state(world,root.relative(negative))==initial;i++) root=root.relative(negative);
        return root;
    }

    private static boolean samePortal(ServerLevel world,BlockPos first,BlockPos second) {
        return second!=null && canonical(world,first).equals(canonical(world,second));
    }

    private void clearNavigation() { if (navigation!=null) navigation.cancel(); navigation=null; }
    @Override public void cancel() { clearNavigation(); body.stop(); }
    @Override public boolean allowsTransit(String dimension) { return body.latestPortal()!=previous; }
    @Override public boolean yieldForDefense() {
        if (inside(body.player()) || arrival!=null) return false;
        clearNavigation();
        phase="approaching";
        return true;
    }
    @Override public Object progress() {
        var actor=body.player();
        var result=new LinkedHashMap<String,Object>();
        result.put("phase",phase);
        result.put("portal",WorldAccess.coords(entrance));
        result.put("feet",WorldAccess.coords(actor.blockPosition()));
        result.put("dimension",WorldAccess.dimension(actor.level()));
        result.put("cooldownTicks",actor.getPortalCooldown());
        result.put("touchingPortal",inside(actor));
        result.put("cooldownStalledTicks",cooldownStalled);
        if (arrival!=null) result.put("arrival",WorldAccess.coords(arrival.feet()));
        return result;
    }
}
