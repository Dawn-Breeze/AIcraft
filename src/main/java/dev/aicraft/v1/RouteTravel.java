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
    private final Set<RouteBook.Edge> excluded=new HashSet<>();
    private final List<String> checkpoints=new ArrayList<>();
    private RouteBook.Edge edge;
    private RouteBook.Point reached;
    private Navigation navigation;
    private Vec3 beforePortal;
    private String fromDimension;
    private int pearls, elapsed, attempts;
    private boolean crossing, fired;

    RouteTravel(RouteBook book,RobotBody body,RouteBook.Point goal,int pearls) {
        this.book=book; this.body=body; this.goal=goal; this.pearls=pearls;
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (actor.containerMenu!=actor.inventoryMenu) return failed("MENU_BUSY");
        if (edge==null) {
            if (matches(goal,2)) return Receipt.verified(progress());
            if (reached!=null && !matches(reached,8)) reached=null;
            var plan=book.plan(body,goal,pearls,excluded,reached);
            if ((plan==null || plan.edges().isEmpty()) && reached!=null) plan=book.plan(body,goal,pearls,excluded,null);
            if (plan==null || plan.edges().isEmpty() || attempts++>=128) return failed("NO_REACHABLE_ROUTE");
            edge=plan.edges().getFirst();
            var end=edge.to().equals(goal.id())?goal:book.point(edge.to());
            if (edge.mode().equals("walk")) {
                if(!startWalk(end.pos())) return rejectLeg();
            } else {
                var start=book.point(edge.from());
                navigation=new Navigation(body,start.pos(),Navigation.Mode.FEET,null);
            }
        }
        elapsed++;
        if (edge.mode().equals("walk")) {
            var result=navigation.tick();
            if (result==null) return null;
            if (!result.state().equals("verified")) return rejectLeg();
            var end=edge.to().equals(goal.id())?goal:book.point(edge.to());
            if (matches(end,0)) return finishLeg();
            navigation.cancel();
            return elapsed<12000 && startWalk(end.pos()) ? null : rejectLeg();
        }
        var start=book.point(edge.from());
        if (crossing && (!fromDimension.equals(WorldAccess.dimension(actor.level())) ||
                actor.position().distanceToSqr(beforePortal)>64)) {
            if (matches(book.point(edge.to()),8)) return finishLeg();
            book.outletChanged(edge);
            reached=null;
            return rejectLeg();
        }
        var state=WorldAccess.state(actor.level(),start.portal());
        if (state==null || !state.is(switch(edge.mode()){
            case "nether" -> Blocks.NETHER_PORTAL;
            case "end" -> Blocks.END_PORTAL;
            default -> Blocks.END_GATEWAY;
        })) return rejectLeg();
        if (!crossing) {
            var result=navigation.tick();
            if(result==null) return null;
            if(!result.state().equals("verified")) return rejectLeg();
            crossing=true;
            fromDimension=WorldAccess.dimension(actor.level());
            beforePortal=actor.position();
            navigation=new Navigation(body,start.portal(),Navigation.Mode.FEET,null);
        }
        if (edge.mode().equals("gateway_pearl")) {
            if (!fired && !throwPearl(start.portal())) return rejectLeg();
        } else {
            if (edge.mode().equals("end")) {
                // Ground pathfinding treats an end portal as a hazard. Cross from a registered nearby foothold.
                var aim=Vec3.atCenterOf(start.portal());
                if (actor.position().distanceToSqr(aim)>16) return rejectLeg();
                if (actor.blockPosition().getX()==start.portal().getX() && actor.blockPosition().getZ()==start.portal().getZ()) body.stop();
                else {
                    body.lookAt(aim);
                    body.input(.6f,0,false,false,false,false,false);
                }
            } else {
                var result=navigation.tick();
                if (result!=null && !result.state().equals("verified")) return rejectLeg();
            }
        }
        return elapsed>2400 || fired && elapsed>shotDeadline ? failed("EFFECT_UNCONFIRMED") : null;
    }
    private int shotDeadline;
    private boolean startWalk(BlockPos goalPos) {
        var actor=body.player();
        var current=actor.blockPosition();
        if(current.distSqr(goalPos)<=64*64 && WorldAccess.state(actor.level(),goalPos)!=null) {
            navigation=new Navigation(body,goalPos,Navigation.Mode.FEET,null);
            return true;
        }
        var delta=Vec3.atBottomCenterOf(goalPos).subtract(actor.position()).normalize();
        for(int step:new int[]{56,40,24,12}) {
            var center=BlockPos.containing(actor.position().add(delta.scale(step)));
            for(int dy:new int[]{0,1,-1,2,-2}) {
                var next=center.offset(0,dy,0);
                if(next.distSqr(goalPos)<current.distSqr(goalPos) && WorldAccess.standable(actor.level(),actor,next)) {
                    navigation=new Navigation(body,next,Navigation.Mode.FEET,null);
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
    private Receipt rejectLeg() {
        excluded.add(edge);
        resetLeg();
        return null;
    }
    private void resetLeg() {
        cancel();
        edge=null; navigation=null; crossing=false; fired=false; elapsed=0;
    }
    @Override public boolean allowsTransit(String dimension) {
        return crossing && !edge.mode().equals("gateway") && !edge.mode().equals("gateway_pearl") && !dimension.equals(fromDimension);
    }
    @Override public boolean yieldForDefense() {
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
            "checkpoints",List.copyOf(checkpoints),"next",edge==null?"":edge.to(),"pearlsRemaining",pearls,"crossing",crossing);
    }
    @Override public void cancel() { if(navigation!=null) navigation.cancel(); body.stop(); }
}
