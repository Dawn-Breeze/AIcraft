package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** A short, reversible water route from a dry foothold. Digging keeps its separate fluid rules. */
final class WaterWork implements Work {
    private static final int AIR_MARGIN=48, ACTION_TIMEOUT=32;
    private record Node(BlockPos feet,Node parent,int cost,int diveTicks,int length,boolean wet) {}
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos origin, target;
    private final Predicate<BlockPos> contact;
    private final Supplier<Work> actionFactory;
    private List<BlockPos> path=List.of();
    private BlockPos seal;
    private boolean emergency, planned, returning, submerged, airRejected, retreatRerouted;
    private int index, arrived, stepTicks, actionTicks, estimatedDive;
    private Navigation walking;
    private Work action;
    private Receipt actionResult;

    WaterWork(RobotBody body,BlockPos target,Predicate<BlockPos> contact,Supplier<Work> actionFactory) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        origin=actor.blockPosition().immutable();
        this.target=target;
        this.contact=contact;
        this.actionFactory=actionFactory;
    }

    private Failures failures;

    static final class Failures {
        private static final int LIMIT=8;
        private static final long TTL=400L;
        private final java.util.IdentityHashMap<ServerLevel, java.util.LinkedHashMap<BlockPos, Long>> entries=new java.util.IdentityHashMap<>();

        int penalty(ServerLevel w,BlockPos p) {
            var marks=entries.get(w);
            if (marks==null) return 0;
            long now=w.getGameTime();
            return marks.getOrDefault(p,Long.MIN_VALUE)>now?45:0;
        }

        void mark(ServerLevel w,BlockPos p) {
            long now=w.getGameTime();
            var marks=entries.computeIfAbsent(w,ignored -> new java.util.LinkedHashMap<>());
            marks.entrySet().removeIf(entry -> entry.getValue()<=now);
            marks.remove(p);
            marks.put(p.immutable(),now + TTL);
            while (marks.size()>LIMIT) {
                var iterator=marks.entrySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }

        void clear() {
            entries.clear();
        }
    }

    static WaterWork rescue(RobotBody body) {
        var swim=new WaterWork(body,body.player().blockPosition().immutable(),pos -> false,null);
        swim.emergency=true;
        return swim;
    }

    static WaterWork rescue(RobotBody body,Failures memory) {
        var swim=rescue(body);
        swim.failures=memory;
        return swim;
    }

    static boolean danger(ServerPlayer actor) {
        if (!actor.isInWater()) return false;
        var breathing=actor.getEffect(MobEffects.WATER_BREATHING);
        return actor.getHealth()<=8 || actor.isEyeInFluid(FluidTags.WATER)
                && actor.getAirSupply()<=140 && (breathing==null || breathing.getDuration()<=140);
    }

    static boolean nearWater(ServerLevel world,BlockPos target) {
        for (var pos : BlockPos.betweenClosed(target.offset(-2,-2,-2),target.offset(2,1,2)))
            if (water(world,pos)) return true;
        return false;
    }

    static boolean wading(ServerPlayer actor,BlockPos feet) {
        var world=actor.level();
        var floor=WorldAccess.state(world,feet.below());
        return water(world,feet) && !water(world,feet.above()) && SafeExcavation.dry(floor)
                && floor.isFaceSturdy(world,feet.below(),Direction.UP) && passable(actor,feet);
    }

    private static boolean water(ServerLevel world,BlockPos feet) {
        var state=WorldAccess.state(world,feet);
        return state!=null && !state.is(Blocks.BUBBLE_COLUMN) && state.getFluidState().is(FluidTags.WATER);
    }

    private static boolean passable(ServerPlayer actor,BlockPos feet) {
        var world=actor.level();
        var lower=WorldAccess.state(world,feet);
        var upper=WorldAccess.state(world,feet.above());
        if (!(SafeExcavation.dry(lower) || water(world,feet)) || !(SafeExcavation.dry(upper) || water(world,feet.above()))) return false;
        return world.noCollision(actor,actor.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.atBottomCenterOf(feet)));
    }

    private boolean wet(BlockPos feet) { return water(world,feet) || water(world,feet.above()); }
    private boolean headWet(BlockPos feet) { return water(world,BlockPos.containing(Vec3.atBottomCenterOf(feet).add(0,actor.getEyeHeight(),0))); }
    private boolean enoughAir(int ticks) {
        if (ticks==0) return true;
        var breathing=actor.getEffect(MobEffects.WATER_BREATHING);
        return actor.getAirSupply()>=ticks+AIR_MARGIN || breathing!=null && breathing.getDuration()>=ticks+AIR_MARGIN;
    }

    @Override public Receipt tick() {
        if (!body.online() || body.player()!=actor || actor.level()!=world) return Receipt.blocked("BODY_CHANGED",progress());
        if (emergency && !planned) {
            planned=true;
            var exit=plan(origin,true);
            if (exit==null) return Receipt.blocked("NO_LOCAL_WATER_EXIT",progress());
            estimatedDive=exit.diveTicks();
            seal=lowerInlet(exit);
            path=List.copyOf(backtrack(exit));
            index=path.size()-2;
            returning=true;
            actionResult=Receipt.verified(Map.of());
        }
        if (!planned) {
            planned=true;
            if (!actor.onGround() || !SafeExcavation.safeStanding(world,actor,origin) || origin.distSqr(target)>12*12)
                return Receipt.blocked("WATER_APPROACH_NEEDS_SHORE",progress());
            var route=plan(origin,false);
            if (route==null) return Receipt.blocked(airRejected?"DIVE_AIR_BUDGET":"NO_WATER_APPROACH",progress());
            estimatedDive=route.diveTicks();
            path=List.copyOf(backtrack(route).reversed());
            index=1;
            return null;
        }
        submerged|=actor.isEyeInFluid(FluidTags.WATER);
        if (!returning && (danger(actor) || actor.isEyeInFluid(FluidTags.WATER) && !enoughAir(returnTicks())))
            startReturn(Receipt.blocked("DIVE_AIR_RESERVE_REACHED"),arrived);
        if (returning && index<0) return shoreResult();
        if (!returning && index>=path.size()) {
            body.stop();
            if (action==null) action=actionFactory.get();
            var receipt=action.tick();
            if (receipt==null && ++actionTicks<ACTION_TIMEOUT) return null;
            startReturn(receipt==null?Receipt.blocked("WATER_ACTION_TIMEOUT"):receipt,arrived-1);
            return null;
        }
        var next=path.get(index);
        if (reached(next)) {
            stopMotion();
            if (!returning) arrived=index;
            index+=returning?-1:1;
            stepTicks=0;
            return null;
        }
        int stepLimit=wet(next) || actor.isInWater()?60:32;
        if (!passable(actor,next) || ++stepTicks>stepLimit) {
            if (!returning) {
                startReturn(Receipt.blocked("WATER_APPROACH_STALLED"),arrived);
                return null;
            }
            if(emergency&&failures!=null)failures.mark(world,next);
            if (!retreatRerouted) {
                retreatRerouted=true;
                var alternate=plan(actor.blockPosition().immutable(),true);
                if (alternate!=null) {
                    stopMotion();
                    if (emergency) seal=lowerInlet(alternate);
                    path=List.copyOf(backtrack(alternate));
                    index=path.size()-2;
                    stepTicks=0;
                    return null;
                }
            }
            return Receipt.partial("WATER_RETREAT_BLOCKED",progress());
        }
        move(next);
        return null;
    }

    private Node plan(BlockPos start,boolean escape) {
        var frontier=new PriorityQueue<Node>(Comparator.comparingInt(Node::cost));
        var costs=new HashMap<BlockPos,Integer>();
        Node airPocket=null;
        var root=new Node(start,null,0,0,0,wet(start));
        frontier.add(root);
        costs.put(start,0);
        for (int checked=0;!frontier.isEmpty() && checked<(emergency?1550:650);checked++) {
            var node=frontier.remove();
            if (node.cost()!=costs.get(node.feet())) continue;
            // Prefer a dry bank, but retain a reachable breathing space for a sealed cave.
            if (emergency && node.parent()!=null && !water(world,node.feet().above())
                    && wet(node.feet()) && airPocket==null && node.feet().getY()>=origin.getY()) {
                airPocket=node;
                if (actor.getAirSupply()<node.diveTicks()+48) return node;
            }
            boolean destination=escape?(node.parent()!=null || actor.onGround() && !actor.isInWater())
                    && SafeExcavation.safeStanding(world,actor,node.feet())
                    :node.wet() && contact.test(node.feet());
            if (destination) {
                int required=node.diveTicks();
                if (!escape && required>0) {
                    for (Node step=node;step.parent()!=null;step=step.parent())
                        required+=diveTicks(step.feet(),step.parent().feet());
                    required+=ACTION_TIMEOUT;
                }
                if (emergency && node.feet().getY()<origin.getY()-1
                        && (!enoughAir(required) || lowerInlet(node)==null || sealSlot()<0)) continue;
                if (emergency || (escape?actor.getAirSupply()>required+8 || enoughAir(required):enoughAir(required))) {
                    if (emergency && airPocket!=null && !enoughAir(required)) return airPocket;
                    return node;
                }
                airRejected=true;
            }
            if (node.length()>=(emergency?22:15)) continue;
            for (var direction : Direction.values()) {
                var neighbor=node.feet().relative(direction);
                if (direction.getAxis().isVertical()) {
                    if (wet(node.feet())) add(frontier,costs,node,neighbor);
                } else {
                    add(frontier,costs,node,neighbor);
                    add(frontier,costs,node,neighbor.above());
                    add(frontier,costs,node,neighbor.below());
                }
            }
        }
        return airPocket;
    }

    private static ArrayList<BlockPos> backtrack(Node route) {
        var reverse=new ArrayList<BlockPos>();
        for (var node=route;node!=null;node=node.parent()) reverse.add(node.feet());
        return reverse;
    }

    private void add(PriorityQueue<Node> frontier,Map<BlockPos,Integer> costs,Node node,BlockPos feet) {
        if (feet.distSqr(origin)>(emergency?18*18:12*12) || !passable(actor,feet)) return;
        boolean wet=wet(feet);
        if (!wet && !SafeExcavation.safeStanding(world,actor,feet)) return;
        if (feet.getY()!=node.feet().getY()) {
            var upper=feet.getY()>node.feet().getY()?node.feet().above(2):feet.above(2);
            var state=WorldAccess.state(world,upper);
            if (state==null || !state.getCollisionShape(world,upper).isEmpty()) return;
        }
        int stepDive=diveTicks(node.feet(),feet);
        int diveTicks=node.diveTicks()+stepDive;
        int cost=node.cost()+(stepDive>0?stepDive:wet?5:3);
        if(emergency&&failures!=null&&actor.getAirSupply()>80)cost+=failures.penalty(world,feet);
        if (cost>=costs.getOrDefault(feet,Integer.MAX_VALUE)) return;
        costs.put(feet,cost);
        frontier.add(new Node(feet,node,cost,diveTicks,node.length()+1,node.wet() || wet));
    }

    private boolean reached(BlockPos feet) {
        var delta=Vec3.atBottomCenterOf(feet).subtract(actor.position());
        return delta.horizontalDistance()<.42 && Math.abs(delta.y)<.48
                && (wet(feet)?actor.isInWater():actor.onGround());
    }

    private void move(BlockPos feet) {
        if (!actor.isInWater() && !wet(feet) && !wet(actor.blockPosition())) {
            if (walking==null) walking=new Navigation(body,feet,Navigation.Mode.FEET,null).traversalOnly();
            walking.tick();
            return;
        }
        var destination=Vec3.atBottomCenterOf(feet);
        var delta=destination.subtract(actor.position());
        body.lookAt(destination.add(0,actor.getEyeHeight()-delta.y,0));
        boolean jumping=delta.y>.24 || actor.isInWater() && !wet(feet) && !actor.onGround();
        boolean sinking=delta.y<-.23 && actor.isInWater() && wet(feet);
        double horizontal=delta.horizontalDistance();
        float speed=horizontal>.18?(float)Math.min(.75,horizontal*2.5):0;
        body.input(speed,0,false,sinking,jumping,false,false);
    }

    private int diveTicks(BlockPos from,BlockPos to) {
        if (!headWet(from) && !headWet(to)) return 0;
        if (to.getY()<from.getY()) return 40;
        return to.getY()>from.getY()?16:20;
    }

    private int returnTicks() {
        int ticks=0;
        for (int i=Math.min(index,path.size()-1);i>0;i--)
            ticks+=diveTicks(path.get(i),path.get(i-1));
        return Math.max(20,ticks);
    }

    private void startReturn(Receipt receipt,int previous) {
        if (action!=null) action.cancel();
        stopMotion();
        actionResult=receipt;
        returning=true;
        index=previous;
        stepTicks=0;
    }

    // Only descend through a pre-existing, one-block natural throat. Never open the
    // floor under water. Seal from the dry side after reaching a stable landing.
    private BlockPos lowerInlet(Node exit) {
        if (!emergency || exit.feet().getY()>=origin.getY()-1) return null;
        for (var n=exit.parent();n!=null;n=n.parent()) {
            var pos=n.feet().above();
            if (pos.getY()<=exit.feet().getY()+1 || pos.distSqr(exit.feet())>12) continue;
            var state=WorldAccess.state(world,pos);
            if (state==null || !state.is(Blocks.WATER) || !world.mayInteract(actor,pos)) continue;
            boolean narrow=true;
            for (var side:Direction.Plane.HORIZONTAL) {
                var wall=pos.relative(side);
                var block=WorldAccess.state(world,wall);
                if (!SafeExcavation.natural(block) || !SafeExcavation.dry(block)
                        || !block.isFaceSturdy(world,wall,side.getOpposite())) { narrow=false; break; }
            }
            if (!narrow) continue;
            var eye=Vec3.atBottomCenterOf(exit.feet()).add(0,actor.getEyeHeight(),0);
            for (var side:Direction.Plane.HORIZONTAL)
                if (WorldAccess.contact(actor,eye,pos.relative(side),side.getOpposite())!=null) return pos;
        }
        return null;
    }

    private int sealSlot() {
        return HandInventory.find(actor,body.cargoSlot(),stack ->
                stack.is(net.minecraft.world.item.Items.COBBLESTONE)
                || stack.is(net.minecraft.world.item.Items.COBBLED_DEEPSLATE)
                || stack.is(net.minecraft.world.item.Items.DIRT));
    }

    private boolean sealInlet() {
        var state=WorldAccess.state(world,seal);
        if (state==null || !actor.onGround() || !SafeExcavation.safeStanding(world,actor,actor.blockPosition())) return false;
        if (!state.is(Blocks.WATER)) return SafeExcavation.dry(state) && state.isFaceSturdy(world,seal,Direction.UP);
        int slot=sealSlot();
        if (slot<0 || !world.mayInteract(actor,seal) || actor.blockActionRestricted(world,seal,actor.gameMode.getGameModeForPlayer())) return false;
        for (var side:Direction.Plane.HORIZONTAL) {
            var wall=seal.relative(side);
            var block=WorldAccess.state(world,wall);
            if (!SafeExcavation.natural(block) || !block.isFaceSturdy(world,wall,side.getOpposite())) continue;
            var hit=WorldAccess.contact(actor,actor.getEyePosition(),wall,side.getOpposite());
            if (hit==null || HandInventory.hold(actor,slot,body.cargoSlot())<0) continue;
            body.lookAt(hit.getLocation());
            RobotBody.use(actor,hit,net.minecraft.world.InteractionHand.MAIN_HAND);
            var placed=WorldAccess.state(world,seal);
            return SafeExcavation.dry(placed) && placed.isFaceSturdy(world,seal,Direction.UP);
        }
        return false;
    }

    private Receipt shoreResult() {
        if (seal!=null) {
            stopMotion();
            if (!sealInlet()) return Receipt.partial("WATER_INLET_UNSEALED",Map.of("inlet",WorldAccess.coords(seal),"retreat",progress()));
            return Receipt.verified(Map.of("sealed",WorldAccess.coords(seal),"retreat",progress()));
        }
        if (emergency && actor.isEyeInFluid(FluidTags.WATER))
            return Receipt.partial("WATER_ESCAPE_STILL_SUBMERGED",progress());
        if (emergency && (actor.isInWater() || !actor.onGround() || !SafeExcavation.safeStanding(world,actor,actor.blockPosition())))
            return Receipt.partial("WATER_BREATHING_ONLY",progress());
        return new Receipt(actionResult.state(),actionResult.code(),progress());
    }

    private void stopMotion() {
        if (walking!=null) walking.cancel();
        walking=null;
        body.stop();
    }

    @Override public void cancel() { if (action!=null) action.cancel(); stopMotion(); }

    @Override public Object progress() {
        return Map.of("shore",WorldAccess.coords(path.isEmpty()?origin:path.getFirst()),"route",path.stream().map(WorldAccess::coords).toList(),
                "feet",WorldAccess.coords(actor.blockPosition()),"submerged",submerged,"estimatedDiveTicks",estimatedDive,
                "air",actor.getAirSupply(),"returned",returning && index<0,
                "action",actionResult==null?Map.of():actionResult,"retreatRerouted",retreatRerouted);
    }
}
