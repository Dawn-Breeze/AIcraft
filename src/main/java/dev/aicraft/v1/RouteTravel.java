package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class RouteTravel implements Work {
    private final RouteBook book;
    private final RobotBody body;
    private final RouteBook.Point goal;
    private final RouteBook.Point origin;
    private final Set<RouteBook.Edge> excluded=new HashSet<>();
    private final List<String> checkpoints=new ArrayList<>();
    private final List<Map<String,Object>> rejected=new ArrayList<>();
    private RouteBook.Edge edge;
    private RouteBook.Point reached;
    private Navigation navigation;
    private PortalCrossing netherCrossing;
    private PortalTransit.Arrival priorPortal;
    private Vec3 beforePortal;
    private String fromDimension;
    private int pearls, elapsed, attempts;
    private boolean crossing, fired;

    RouteTravel(RouteBook book,RobotBody body,RouteBook.Point goal,int pearls) {
        this.book=book; this.body=body; this.goal=goal; this.pearls=pearls;
        var actor=body.player();
        origin=new RouteBook.Point("@destination",WorldAccess.dimension(actor.level()),WorldAccess.coords(actor.blockPosition()),null,"");
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (actor.containerMenu!=actor.inventoryMenu) return failed("MENU_BUSY");
        if (edge==null) {
            if (matches(goal,2)) {
                if (!checkpoints.isEmpty()) book.arrived(origin,goal,checkpoints);
                return Receipt.verified(progress());
            }
            if (reached!=null && !matches(reached,8)) reached=null;
            var plan=book.plan(body,goal,pearls,excluded,reached);
            if ((plan==null || plan.edges().isEmpty()) && reached!=null) plan=book.plan(body,goal,pearls,excluded,null);
            if (plan==null || plan.edges().isEmpty() || attempts++>=128) return failed("NO_REACHABLE_ROUTE");
            edge=plan.edges().getFirst();
            var end=edge.to().equals(goal.id())?goal:book.point(edge.to());
            if (edge.mode().equals("walk")) {
                if(!startWalk(walkingGoal(end))) return rejectLeg("NO_LOADED_WALK_PREFIX",Map.of("target",end.feet()));
            } else if (edge.mode().equals("nether")) {
                priorPortal=body.latestPortal();
                var start=book.point(edge.from());
                netherCrossing=new PortalCrossing(body,start.portal());
            } else {
                var start=book.point(edge.from());
                navigation=new Navigation(body,start.pos(),Navigation.Mode.FEET,null);
            }
        }
        elapsed++;
        if (netherCrossing!=null) {
            var result=netherCrossing.tick();
            if (result==null) return null;
            if (body.latestPortal()!=priorPortal) book.clearedPortal(body,body.latestPortal());
            if (result.state().equals("verified") && expectedOutlet(book.point(edge.to()))) return finishLeg();
            if (body.latestPortal()!=priorPortal) {
                reached=null;
                return rejectLeg("PORTAL_OUTLET_CHANGED",result.evidence());
            }
            return rejectLeg(result.code(),result.evidence());
        }
        if (edge.mode().equals("walk")) {
            var result=navigation.tick();
            if (result==null) return null;
            if (!result.state().equals("verified")) return rejectLeg(result.code(),result.evidence());
            var end=edge.to().equals(goal.id())?goal:book.point(edge.to());
            if (body.player().blockPosition().equals(walkingGoal(end))) return finishLeg();
            navigation.cancel();
            return elapsed<12000 && startWalk(walkingGoal(end)) ? null : rejectLeg("NO_NEXT_WALK_PREFIX",result.evidence());
        }
        var start=book.point(edge.from());
        if (crossing && (!fromDimension.equals(WorldAccess.dimension(actor.level())) ||
                actor.position().distanceToSqr(beforePortal)>64)) {
            if (matches(book.point(edge.to()),8)) return finishLeg();
            book.outletChanged(edge);
            reached=null;
            return rejectLeg("PORTAL_OUTLET_CHANGED",Map.of("dimension",WorldAccess.dimension(actor.level()),
                    "feet",WorldAccess.coords(actor.blockPosition())));
        }
        var state=WorldAccess.state(actor.level(),start.portal());
        if (state==null || !state.is(switch(edge.mode()){
            case "nether" -> Blocks.NETHER_PORTAL;
            case "end" -> Blocks.END_PORTAL;
            default -> Blocks.END_GATEWAY;
        })) return rejectLeg(state==null?"PORTAL_UNLOADED":"PORTAL_BLOCK_CHANGED",Map.of("portal",start.entrance()));
        if (!crossing) {
            var result=navigation.tick();
            if(result==null) return null;
            if(!result.state().equals("verified")) return rejectLeg(result.code(),result.evidence());
            crossing=true;
            fromDimension=WorldAccess.dimension(actor.level());
            beforePortal=actor.position();
            navigation=new Navigation(body,start.portal(),Navigation.Mode.FEET,null);
        }
        if (edge.mode().equals("gateway_pearl")) {
            if (!fired && !throwPearl(start.portal())) return rejectLeg("GATEWAY_PEARL_UNAVAILABLE",Map.of("portal",start.entrance()));
        } else {
            if (edge.mode().equals("end")) {
                // Ground pathfinding treats an end portal as a hazard. Cross from a registered nearby foothold.
                var aim=Vec3.atCenterOf(start.portal());
                if (actor.position().distanceToSqr(aim)>16) return rejectLeg("END_PORTAL_OUT_OF_RANGE",Map.of("portal",start.entrance()));
                if (actor.blockPosition().getX()==start.portal().getX() && actor.blockPosition().getZ()==start.portal().getZ()) body.stop();
                else {
                    body.lookAt(aim);
                    body.input(.6f,0,false,false,false,false,false);
                }
            } else {
                var result=navigation.tick();
                if (result!=null && !result.state().equals("verified")) return rejectLeg(result.code(),result.evidence());
            }
        }
        return elapsed>2400 || fired && elapsed>shotDeadline ? failed("EFFECT_UNCONFIRMED") : null;
    }
    private int shotDeadline;
    private boolean expectedOutlet(RouteBook.Point expected) {
        var arrival=body.latestPortal();
        if (arrival==null || !expected.dimension().equals(WorldAccess.dimension(arrival.world()))) return false;
        if (expected.portal()==null) return arrival.feet().distSqr(expected.pos())<=36;
        var outlet=PortalCrossing.nearbyPortal(arrival.world(),arrival.feet());
        return outlet!=null && PortalCrossing.canonical(arrival.world(),outlet)
                .equals(PortalCrossing.canonical(arrival.world(),expected.portal()));
    }
    private BlockPos walkingGoal(RouteBook.Point end) {
        var actor=body.player();
        var portal=end.portal();
        if (portal!=null && !PortalCrossing.safe(actor,end.pos())) {
            var approach=PortalCrossing.approachStand(actor.level(),actor,portal);
            if (approach!=null) return approach;
        }
        return end.pos();
    }
    private boolean startWalk(BlockPos goalPos) {
        var actor=body.player();
        var current=actor.blockPosition();
        if(current.distSqr(goalPos)<=224*224) {
            navigation=new Navigation(body,goalPos,Navigation.Mode.FEET,null).exploreFrontier().traversalOnly();
            return true;
        }
        var delta=Vec3.atBottomCenterOf(goalPos).subtract(actor.position()).normalize();
        for(int step:new int[]{56,40,24,12}) {
            var center=BlockPos.containing(actor.position().add(delta.scale(step)));
            for(int dy:new int[]{0,1,-1,2,-2}) {
                var next=center.offset(0,dy,0);
                if(next.distSqr(goalPos)<current.distSqr(goalPos) && WorldAccess.standable(actor.level(),actor,next)) {
                    navigation=new Navigation(body,next,Navigation.Mode.FEET,null).traversalOnly();
                    return true;
                }
            }
        }
        return false;
    }
    private boolean throwPearl(BlockPos gate) {
        var actor=body.player();
        var aim=Vec3.atCenterOf(gate);
        var eye=actor.getEyePosition();
        if(pearls<1 || eye.distanceTo(aim)>4 || !WorldAccess.loadedRay(actor.level(),eye,aim) ||
                actor.level().clip(new net.minecraft.world.level.ClipContext(eye,aim,
                    net.minecraft.world.level.ClipContext.Block.COLLIDER,net.minecraft.world.level.ClipContext.Fluid.NONE,actor))
                    .getType()!=net.minecraft.world.phys.HitResult.Type.MISS) return false;
        var hand=InteractionHand.OFF_HAND;
        int selected=actor.getInventory().getSelectedSlot();
        if(!actor.getOffhandItem().is(Items.ENDER_PEARL)) {
            hand=InteractionHand.MAIN_HAND;
            int slot=0;
            while(slot<9 && !actor.getInventory().getItem(slot).is(Items.ENDER_PEARL)) slot++;
            if(slot==9) return false;
            actor.getInventory().setSelectedSlot(slot);
        }
        try {
            body.lookAt(aim);
            fired=actor.gameMode.useItem(actor,actor.level(),actor.getItemInHand(hand),hand).consumesAction();
            if(fired) { pearls--; shotDeadline=elapsed+120; }
            return fired;
        } finally { actor.getInventory().setSelectedSlot(selected); }
    }
    private boolean matches(RouteBook.Point point,int radius) {
        var actor=body.player();
        return point.dimension().equals(WorldAccess.dimension(actor.level())) && actor.blockPosition().distSqr(point.pos())<=radius*radius;
    }
    private Receipt finishLeg() {
        book.traversed(edge,elapsed);
        checkpoints.add(edge.to());
        reached=edge.to().equals(goal.id())?goal:book.point(edge.to());
        resetLeg();
        return null;
    }
    private Receipt rejectLeg(String code,Object evidence) {
        var detail=new LinkedHashMap<String,Object>();
        if (evidence instanceof Map<?,?> map) for (String key : List.of("target","feet","blocker","unloadedChunks","portal","dimension")) {
            if (map.containsKey(key)) detail.put(key,map.get(key));
        }
        if (rejected.size()>=8) rejected.removeFirst();
        rejected.add(Map.of("from",edge.from(),"to",edge.to(),"mode",edge.mode(),"code",code,"evidence",detail));
        excluded.add(edge);
        resetLeg();
        return null;
    }
    private void resetLeg() {
        cancel();
        edge=null; navigation=null; netherCrossing=null; crossing=false; fired=false; elapsed=0;
    }
    @Override public boolean allowsTransit(String dimension) {
        if (netherCrossing!=null) return netherCrossing.allowsTransit(dimension);
        return crossing && !edge.mode().equals("gateway") && !edge.mode().equals("gateway_pearl") && !dimension.equals(fromDimension);
    }
    @Override public boolean yieldForDefense() {
        if (netherCrossing!=null) return netherCrossing.yieldForDefense();
        if(crossing) return false;
        if(reached!=null && !matches(reached,4)) reached=null;
        resetLeg();
        return true;
    }
    private Receipt failed(String code) {
        return attempts>0 ? Receipt.partial(code,progress()) : Receipt.blocked(code,progress());
    }
    @Override public Object progress() {
        var actor=body.player();
        return Map.of("target",goal.id(),"dimension",WorldAccess.dimension(actor.level()),"feet",WorldAccess.coords(actor.blockPosition()),
            "checkpoints",List.copyOf(checkpoints),"next",edge==null?"":edge.to(),"pearlsRemaining",pearls,"crossing",crossing,
                "rejectedLegs",List.copyOf(rejected));
    }
    @Override public void cancel() {
        if(navigation!=null) navigation.cancel();
        if(netherCrossing!=null) netherCrossing.cancel();
        body.stop();
    }
}
