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
    private final String tripId;
    private final List<RouteBook.Leg> legs=new ArrayList<>();
    private final Set<RouteBook.Edge> excluded=new HashSet<>();
    private final List<String> checkpoints=new ArrayList<>();
    private final List<Map<String,Object>> rejected=new ArrayList<>();
    private RouteBook.Edge edge;
    private RouteBook.Point reached;
    private Navigation navigation;
    private PortalDiscovery discovery;
    private RouteChunkWindow destinationWindow;
    private Set<net.minecraft.world.level.ChunkPos> destinationChunks;
    private SegmentedElytra flight;
    private PrecisionElytra precision;
    private boolean precisionTried;
    private int precisionWait;
    private PassageExit passageExit;
    private Object flightEvidence, passageEvidence;
    private String passageFailure;
    private int rockets, rocketBudget, destinationWait;
    private boolean destinationChecked, discoveryReady, passageChecked;
    private int passageTicks;
    private RouteBook.Location legStart;
    private final List<List<Integer>> legVia=new ArrayList<>();
    private PortalCrossing netherCrossing;
    private PortalTransit.Arrival priorPortal;
    private Vec3 beforePortal;
    private String fromDimension;
    private int pearls, elapsed, attempts;
    private boolean crossing, fired;
    private boolean settled;
    private boolean containerGoal;
    private Warehouse.Bin routeBin;
    private final List<Object> alternatives=new ArrayList<>();
    private RouteBook.Plan initialPlan;

    static RouteTravel toContainer(RouteBook book,RobotBody body,RouteBook.Point goal,RouteBook.Plan plan) {
        var route=new RouteTravel(book,body,goal,0);
        route.containerGoal=true;
        route.initialPlan=plan;
        return route;
    }

    RouteTravel(RouteBook book,RobotBody body,RouteBook.Point goal,int pearls) {
        this(book,body,goal,pearls,null);
    }
    RouteTravel(RouteBook book,RobotBody body,RouteBook.Point goal,int pearls,RouteBook.Trip previous) {
        this.book=book; this.body=body; this.goal=goal; this.pearls=pearls;
        var actor=body.player();
        origin=previous==null?new RouteBook.Point("@destination",WorldAccess.dimension(actor.level()),WorldAccess.coords(actor.blockPosition()),null,""):
                previous.origin();
        tripId=previous==null||previous.id()==null?UUID.randomUUID().toString():previous.id();
        if (previous!=null) {
            checkpoints.addAll(previous.passed());
            legs.addAll(previous.legs());
        }
    }
    RouteTravel withRockets(int value) { rockets=rocketBudget=value; return this; }

    private RouteBook.Point point(String id) { return book.point(id,discovery); }

    private boolean prepareDestination() {
        var actor=body.player();
        if (!destinationChecked) {
            var level=MachineFiles.level(actor.level().getServer(),goal.dimension());
            if (rockets>0 && level!=null && !level.isOutsideBuildHeight(goal.pos()) && level.getWorldBorder().isWithinBounds(goal.pos())) {
                if (destinationWindow==null) {
                    destinationWindow=new RouteChunkWindow(level);
                    destinationChunks=new LinkedHashSet<>();
                    RouteChunkWindow.area(destinationChunks,goal.pos(),2);
                }
                if (!destinationWindow.update(destinationChunks,8) && ++destinationWait<140) return false;
            }
            destinationChecked=true;
        }
        return true;
    }

    private boolean readyForPlanning() {
        if (!prepareDestination()) return false;
        if (containerGoal || discoveryReady) return true;
        if (discovery==null) discovery=book.discover(body,goal);
        return discoveryReady=discovery.tick();
    }
    @Override public Receipt tick() {
        var actor=body.player();
        if (actor.containerMenu!=actor.inventoryMenu) return failed("MENU_BUSY");
        if(goal.id().equals("@destination")&&goal.dimension().equals(WorldAccess.dimension(actor.level()))
                &&actor.level().isLoaded(goal.pos())&&edge==null&&!containerGoal){
            routeBin=MachineAccess.routeBin(actor.level(),goal.pos());
            if(routeBin!=null)containerGoal=true;
        }
        if(routeBin!=null&&goal.dimension().equals(WorldAccess.dimension(actor.level()))&&actor.level().isLoaded(goal.pos())
                &&routeBin.c() instanceof net.minecraft.world.entity.Entity e&&(!e.isAlive()||!e.blockPosition().equals(goal.pos())))
            return failed("MACHINE_CONTAINER_CHANGED");
        // Zone minima are chunk hints, not necessarily a container or a standable cell.
        if(zoneProbe()&&actor.level().isLoaded(goal.pos())&&goal.dimension().equals(WorldAccess.dimension(actor.level()))
                &&actor.onGround()&&actor.blockPosition().distSqr(goal.pos())<=128*128){
            settled=true;
            return Receipt.verified(progress());
        }
        if (!precisionTried && edge==null && !containerGoal && goal.dimension().equals(WorldAccess.dimension(actor.level()))) {
            var landing=walkingGoal(goal);
            // Compare longer indoor flights against the door network before committing to takeoff.
            if (actor.blockPosition().distSqr(landing)>96*96 && PrecisionElytra.inRange(body,landing,rockets)) {
                if (!readyForPlanning()) return null;
                var alternative=plan(null);
                if (alternative!=null && alternative.edges().stream().anyMatch(e->!e.mode().equals("walk") && !e.mode().equals("elytra")))
                    precisionTried=true;
            }
            if (!precisionTried && PrecisionElytra.inRange(body,landing,rockets)) {
                if (++precisionWait<=12 && PrecisionElytra.awaitingFooting(actor)) return null;
                if (WorldAccess.state(actor.level(),landing)==null && !prepareDestination()) return null;
            }
            if (!precisionTried) precision=PrecisionElytra.local(body,landing,1,rockets,false);
            precisionTried=true;
        }
        if (precision!=null) {
            elapsed++;
            var result=precision.tick();
            if (result==null) return null;
            var touchdown=precision.touchdown();
            flightEvidence=result.evidence();
            rockets-=precision.rocketsUsed();
            precision.cancel();
            precision=null;
            if (result.state().equals("verified") && reachedDestination(actor)) {
                var actual=RouteBook.location(actor);
                var start=new RouteBook.Location(origin.dimension(),origin.feet());
                legs.add(new RouteBook.Leg("@here",goal.id(),"elytra",elapsed,start,actual,
                        List.of(touchdown==null?actual.feet():WorldAccess.coords(touchdown))));
                checkpoints.add(goal.id());
                recordTrip("complete","OK");
                settled=true;
                return Receipt.verified(progress());
            }
            if (!actor.onGround()) return failed(result.code());
            elapsed=0;
        }
        if (edge==null) {
            if (passageFailure!=null) return failed(passageFailure);
            if (passageExit==null && actor.onGround() && goal.dimension().equals(WorldAccess.dimension(actor.level()))
                    && reachedDestination(actor) && PortalCrossing.safe(actor,actor.blockPosition())) {
                book.verifiedLegacyFeet(goal,actor);
                recordTrip("complete","OK");
                settled=true;
                return Receipt.verified(progress());
            }
            if (retreatFromPassage()) return null;
            if (!readyForPlanning()) return null;
            if (reached!=null && !matches(reached,8)) reached=null;
            var plan=initialPlan==null ? plan(reached) : initialPlan;
            initialPlan=null;
            if ((plan==null || plan.edges().isEmpty()) && reached!=null) plan=plan(null);
            if (plan==null || plan.edges().isEmpty() || attempts++>=128) return failed("NO_REACHABLE_ROUTE");
            edge=plan.edges().getFirst();
            legStart=RouteBook.location(actor);
            var end=edge.to().equals(goal.id())?goal:point(edge.to());
            if(!edge.mode().equals("walk")&&!containerGoal&&goal.dimension().equals(WorldAccess.dimension(actor.level()))
                    &&goal.portal()==null){
                if(actor.level().isLoaded(goal.pos())){
                    var last=walkingGoal(goal);
                    if(!MachineAccess.path(actor.level(),last)||!PortalCrossing.safe(actor,last))return failed("UNSAFE_FINAL_STANCE");
                }else if(!rejected.isEmpty()&&!edge.verified()&&!edge.mode().equals("elytra"))
                    return rejectLeg("FINAL_STANCE_UNOBSERVED",Map.of("target",goal.feet()));
                if(!rejected.isEmpty()){
                    if(alternatives.size()>=8)alternatives.removeFirst();
                    alternatives.add(Map.of("mode",edge.mode(),"from",edge.from(),"to",edge.to(),
                            "after",rejected.getLast(),"remainingRockets",rockets,"routeTicks",plan.ticks()));
                }
            }
            if (edge.mode().equals("walk")) {
                if(!startWalk(end)) return rejectLeg("NO_LOADED_WALK_PREFIX",Map.of("target",end.feet()));
            } else if (edge.mode().equals("elytra")) {
                flight=new SegmentedElytra(body,walkingGoal(end),rockets);
            } else if (edge.mode().equals("nether")) {
                priorPortal=body.latestPortal();
                var start=point(edge.from());
                netherCrossing=new PortalCrossing(body,start.portal());
            } else {
                var start=point(edge.from());
                navigation=new Navigation(body,start.pos(),Navigation.Mode.FEET,null).traversalOnly();
            }
        }
        elapsed++;
        if (flight!=null) {
            var result=flight.tick();
            if (result==null) return null;
            flightEvidence=result.evidence();
            rockets=flight.rocketsRemaining();
            for (var landing : flight.landings()) legVia.add(WorldAccess.coords(landing));
            var end=edge.to().equals(goal.id())?goal:point(edge.to());
            if (result.state().equals("verified") && actor.blockPosition().equals(walkingGoal(end))) return finishLeg();
            if (!actor.onGround()) return failed(result.code());
            return rejectLeg(result.code(),result.evidence());
        }
        if (edge.mode().equals("walk") && elapsed%10==0 && actor.onGround() && legVia.size()<24) {
            var position=actor.blockPosition();
            var last=legVia.isEmpty()?legStart.pos():new BlockPos(legVia.getLast().get(0),legVia.getLast().get(1),legVia.getLast().get(2));
            if (last.distSqr(position)>=16*16) legVia.add(WorldAccess.coords(position));
        }
        if (netherCrossing!=null) {
            var result=netherCrossing.tick();
            if (result==null) return null;
            if (body.latestPortal()!=priorPortal) book.clearedPortal(body,body.latestPortal());
            if (result.state().equals("verified") && expectedOutlet(point(edge.to()))) return finishLeg();
            if (body.latestPortal()!=priorPortal) {
                var actual=body.latestPortal();
                if (actual!=null) {
                    var arrival=new RouteBook.Location(WorldAccess.dimension(actual.world()),WorldAccess.coords(actual.feet()));
                    legs.add(new RouteBook.Leg(edge.from(),"",actual.departure().mode(),elapsed,legStart,arrival,List.of()));
                    recordTrip("in_progress","PORTAL_OUTLET_CHANGED");
                }
                reached=null;
                refreshDiscovery();
                return rejectLeg("PORTAL_OUTLET_CHANGED",result.evidence());
            }
            return rejectLeg(result.code(),result.evidence());
        }
        if (edge.mode().equals("walk")) {
            var result=navigation.tick();
            if (result==null) return null;
            if (!result.state().equals("verified")) return rejectLeg(result.code(),result.evidence());
            var end=edge.to().equals(goal.id())?goal:point(edge.to());
            if (touch(end) ? reachedDestination(body.player()) : body.player().blockPosition().equals(walkingGoal(end))) return finishLeg();
            navigation.cancel();
            return elapsed<12000 && startWalk(end) ? null : rejectLeg("NO_NEXT_WALK_PREFIX",result.evidence());
        }
        var start=point(edge.from());
        if (crossing && (!fromDimension.equals(WorldAccess.dimension(actor.level())) ||
                actor.position().distanceToSqr(beforePortal)>64)) {
            var expected=point(edge.to());
            var actual=body.latestPortal();
            boolean witnessed=actual!=null && actual!=priorPortal && actual.departure().world()==MachineFiles.level(actor.level().getServer(),fromDimension)
                    && actual.departure().mode().equals(edge.mode())
                    && actual.departure().entry().distSqr(start.portal())<=8;
            if (witnessed) {
                if (matches(expected,12)) return finishTransit();
                // An unvisited gateway or changed respawn point can lead to a different landing.
                legs.add(new RouteBook.Leg(edge.from(),"",edge.mode(),elapsed,legStart,RouteBook.location(actor),List.of()));
                recordTrip("in_progress","PORTAL_OUTLET_CHANGED");
                reached=null;
                rejectLeg("PORTAL_OUTLET_CHANGED",Map.of("feet",WorldAccess.coords(actor.blockPosition())));
                refreshDiscovery();
                return null;
            }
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
            priorPortal=body.latestPortal();
            navigation.cancel();
            navigation=null;
            fromDimension=WorldAccess.dimension(actor.level());
            beforePortal=actor.position();
            if (edge.mode().equals("end") && actor.level().dimension()==net.minecraft.world.level.Level.END)
                actor.seenCredits=true; // The embedded player has no client to dismiss the credits screen.
        }
        if (edge.mode().equals("gateway_pearl")) {
            if (!fired && actor.level().getBlockEntity(start.portal()) instanceof net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity gate
                    && gate.isCoolingDown()) return elapsed>2400?failed("GATEWAY_COOLDOWN_TIMEOUT"):null;
            if (!fired && !throwPearl(start.portal())) return rejectLeg("GATEWAY_PEARL_UNAVAILABLE",Map.of("portal",start.entrance()));
        } else {
            var aim=Vec3.atCenterOf(start.portal());
            if (actor.position().distanceToSqr(aim)>25) return rejectLeg("PORTAL_OUT_OF_RANGE",Map.of("portal",start.entrance()));
            body.lookAt(aim);
            boolean centered=actor.position().subtract(aim).horizontalDistance()<.22;
            body.input(centered?0:.6f,0,false,false,actor.onGround() && start.portal().getY()>actor.blockPosition().getY(),false,false);
        }
        return elapsed>2400 || fired && elapsed>shotDeadline ? failed("EFFECT_UNCONFIRMED") : null;
    }

    private boolean retreatFromPassage() {
        if (passageChecked) return false;
        var actor=body.player();
        boolean sameDimension=goal.dimension().equals(WorldAccess.dimension(actor.level()));
        if (passageExit==null) {
            if (sameDimension && goal.pos().distSqr(actor.blockPosition())<64*64
                    && goal.pos().getY()-actor.blockPosition().getY()<12
                    && !ExcavationPassages.surface(actor.level(),goal.pos())) {
                passageChecked=true;
                return false;
            }
            passageExit=PassageExit.find(body,sameDimension?goal.pos():null);
            if (passageExit==null) {
                passageChecked=true;
                return false;
            }
            legStart=RouteBook.location(actor);
            passageTicks=0;
        }
        passageTicks++;
        var result=passageExit.tick();
        if (result==null) return true;
        passageEvidence=Map.of("code",result.code(),"exit",result.evidence());
        var arrival=RouteBook.location(actor);
        if (!arrival.equals(legStart)) {
            legs.add(new RouteBook.Leg("@here","@passage_exit","passage_exit",passageTicks,legStart,arrival,List.of()));
            recordTrip("in_progress",result.code());
        }
        passageExit.cancel();
        passageExit=null;
        if (!result.state().equals("verified")) passageFailure=result.code();
        initialPlan=null;
        if (discovery!=null) refreshDiscovery();
        passageChecked=true;
        reached=null;
        return true;
    }
    private void refreshDiscovery() {
        if (discovery!=null) discovery.close();
        discovery=null;
        discoveryReady=false;
    }
    private Receipt finishTransit() {
        finishLeg();
        reached=null;
        refreshDiscovery();
        return null;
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
            var remembered=book.rememberedPortalStand(end,actor);
            if (remembered!=null) return remembered;
            var approach=PortalCrossing.approachStand(actor.level(),actor,portal);
            if (approach!=null) return approach;
        } else if (portal==null && (end.landmark()==null || end.landmark().support()==null)
                && WorldAccess.state(actor.level(),end.pos())!=null
                && !PortalCrossing.safe(actor,end.pos())) {
            for (int dy:new int[]{-1,1,-2,2}) if (MachineAccess.path(actor.level(),end.pos().above(dy))&&PortalCrossing.safe(actor,end.pos().above(dy))) return end.pos().above(dy);
            if (!end.id().equals("@destination")) return end.pos();
            BlockPos best=null;
            double cost=Double.POSITIVE_INFINITY;
            for (var pos:BlockPos.betweenClosed(end.pos().offset(-2,-2,-2),end.pos().offset(2,2,2))) {
                double distance=pos.distSqr(end.pos());
                if (distance>4 || !MachineAccess.path(actor.level(),pos) || !PortalCrossing.safe(actor,pos)) continue;
                double score=distance*8+Math.min(8,Math.sqrt(actor.blockPosition().distSqr(pos)));
                if (score<cost) { best=pos.immutable(); cost=score; }
            }
            if (best!=null) return best;
        }
        return end.pos();
    }
    private RouteBook.Plan plan(RouteBook.Point arrived) {
        return containerGoal ? book.transferPlan(body,goal,excluded,arrived)
                : book.plan(body,goal,pearls,excluded,arrived,false,discovery,rockets);
    }
    private boolean touch(RouteBook.Point point) { return containerGoal && point.id().equals(goal.id()); }
    private boolean zoneProbe(){return containerGoal&&Set.of("@supply","@deposit","@feed").contains(goal.id());}
    private boolean registeredBin(){
        return Set.of("@delivery","@supply","@deposit","@feed").contains(goal.id());
    }
    private boolean reachedDestination(net.minecraft.server.level.ServerPlayer actor) {
        if(routeBin!=null)return MachineAccess.close(actor,routeBin);
        if(containerGoal&&registeredBin()&&actor.level().isLoaded(goal.pos()))return MachineAccess.close(actor,goal.pos());
        return containerGoal ? actor.isWithinBlockInteractionRange(goal.pos(),0) : actor.blockPosition().equals(walkingGoal(goal));
    }
    private boolean startWalk(RouteBook.Point point) {
        var goalPos=touch(point) ? point.pos() : walkingGoal(point);
        var actor=body.player();
        var current=actor.blockPosition();
        if(current.distSqr(goalPos)<=224*224) {
            if(touch(point)&&routeBin!=null){
                navigation=MachineAccess.approach(body,routeBin).exploreFrontier().traversalOnly();
                return true;
            }
            var mode=touch(point) ? Navigation.Mode.TOUCH : Navigation.Mode.FEET;
            navigation=new Navigation(body,goalPos,mode,null).exploreFrontier().traversalOnly();
            if(touch(point)&&registeredBin())navigation.container(goalPos);
            return true;
        }
        var delta=Vec3.atBottomCenterOf(goalPos).subtract(actor.position()).normalize();
        var candidates=new LinkedHashSet<BlockPos>();
        for(int step:new int[]{56,40,24,12}) {
            for(double angle:new double[]{0,Math.PI/6,-Math.PI/6,Math.PI/3,-Math.PI/3}){
                var direction=new Vec3(delta.x*Math.cos(angle)-delta.z*Math.sin(angle),delta.y,
                        delta.x*Math.sin(angle)+delta.z*Math.cos(angle));
                var center=BlockPos.containing(actor.position().add(direction.scale(step)));
                for(int dy:new int[]{0,1,-1,2,-2,4,-4}) {
                    var next=center.offset(0,dy,0);
                    if(next.distSqr(goalPos)<current.distSqr(goalPos) && MachineAccess.path(actor.level(),next)
                            && PortalCrossing.safe(actor,next)){
                        candidates.add(next);break;
                    }
                }
            }
        }
        if(candidates.isEmpty())return false;
        var targets=candidates.stream().map(dev.aicraft.baritone.api.pathing.goals.GoalBlock::new)
                .toArray(dev.aicraft.baritone.api.pathing.goals.Goal[]::new);
        navigation=new Navigation(body,candidates.getFirst(),Navigation.Mode.FEET,null)
                .goal(new dev.aicraft.baritone.api.pathing.goals.GoalComposite(targets)).traversalOnly();
        return true;
    }
    private boolean throwPearl(BlockPos gate) {
        var actor=body.player();
        var aim=Vec3.atCenterOf(gate);
        var eye=actor.getEyePosition();
        if (pearls<1 || actor.getHealth()<=6 || eye.distanceTo(aim)>4 || !EndPortals.clear(actor.level(),actor,eye,aim)) return false;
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
        var completed=edge.to().equals(goal.id())?goal:point(edge.to());
        var actual=RouteBook.location(body.player());
        if(completed.id().equals(goal.id()) && edge.mode().equals("walk") && legStart.equals(actual)
                && (!reachedDestination(body.player()) || !PortalCrossing.safe(body.player(),body.player().blockPosition())))
            return failed("UNSAFE_FINAL_STANCE");
        book.verifiedLegacyFeet(completed,body.player());
        book.traversed(edge,elapsed);
        checkpoints.add(edge.to());
        legs.add(new RouteBook.Leg(edge.from(),edge.to(),edge.mode(),elapsed,legStart,RouteBook.location(body.player()),List.copyOf(legVia)));
        reached=edge.to().equals(goal.id())?goal:point(edge.to());
        recordTrip("in_progress","");
        resetLeg();
        return null;
    }
    private Receipt rejectLeg(String code,Object evidence) {
        if (edge.mode().equals("nether") && code.equals("PORTAL_BLOCK_CHANGED")) book.missingNetherPortal(edge.from());
        var detail=new LinkedHashMap<String,Object>();
        if (evidence instanceof Map<?,?> map) for (String key : List.of("target","feet","blocker","unloadedChunks","portal","dimension")) {
            if (map.containsKey(key)) detail.put(key,map.get(key));
        }
        if (rejected.size()>=8) rejected.removeFirst();
        rejected.add(Map.of("from",edge.from(),"to",edge.to(),"mode",edge.mode(),"code",code,"evidence",detail));
        if(edge.to().equals(goal.id())&&Set.of("NO_INTERACTION_STANCE","INTERACTION_SCAN_INCOMPLETE",
                "TARGET_OUTSIDE_WORLD","TARGET_HAS_NO_SUPPORT","TARGET_IS_AIR","MACHINE_ZONE_FORBIDDEN").contains(code))
            return failed(code);
        excluded.add(edge);
        resetLeg();
        return null;
    }
    private void resetLeg() {
        stopLeg();
        edge=null; navigation=null; netherCrossing=null; flight=null; crossing=false; fired=false; elapsed=0;
        legVia.clear();
    }
    @Override public boolean allowsTransit(String dimension) {
        if (netherCrossing!=null) return netherCrossing.allowsTransit(dimension);
        if (!crossing) return false;
        var arrival=body.latestPortal();
        return arrival!=null && arrival!=priorPortal && arrival.departure().mode().equals(edge.mode())
                && WorldAccess.dimension(arrival.world()).equals(dimension);
    }
    @Override public boolean yieldForDefense() {
        if (precision!=null) return precision.yieldForDefense();
        if (passageExit!=null) return passageExit.yieldForDefense();
        if (netherCrossing!=null) return netherCrossing.yieldForDefense();
        if (flight!=null) return false;
        if(crossing) return false;
        if(reached!=null && !matches(reached,4)) reached=null;
        resetLeg();
        return true;
    }
    private Receipt failed(String code) {
        boolean advanced=advanced();
        if (advanced) recordTrip("partial",code);
        settled=true;
        return advanced ? Receipt.partial(code,progress()) : Receipt.blocked(code,progress());
    }
    private boolean advanced() {
        var actual=RouteBook.location(body.player());
        return !legs.isEmpty() || !actual.dimension().equals(origin.dimension()) || !actual.feet().equals(origin.feet());
    }
    private void recordTrip(String status,String code) {
        if (advanced()) book.rememberTrip(new RouteBook.Trip(origin,goal,List.copyOf(checkpoints),tripId,status,code,
                List.copyOf(legs),RouteBook.location(body.player()),pearls,remainingRockets()));
    }
    private int remainingRockets() {
        return precision!=null?rockets-precision.rocketsUsed():flight==null?rockets:flight.rocketsRemaining();
    }

    @Override public Object progress() {
        var actor=body.player();
        var result=new LinkedHashMap<String,Object>(Map.of("target",goal.id(),"trip",tripId,"dimension",WorldAccess.dimension(actor.level()),"feet",WorldAccess.coords(actor.blockPosition()),
            "checkpoints",List.copyOf(checkpoints),"next",edge==null?"":edge.to(),"pearlsRemaining",pearls,"crossing",crossing,
                "rejectedLegs",List.copyOf(rejected)));
        int remaining=remainingRockets();
        if(!alternatives.isEmpty())result.put("alternatives",List.copyOf(alternatives));
        result.put("rocketsRemaining",remaining);
        FlightRockets.report(result,actor,rocketBudget,remaining);
        result.put("legs",List.copyOf(legs));
        if (discovery!=null) result.put("predictedPortalEdges",discovery.edges().size());
        if (precision!=null) result.put("flight",precision.progress());
        else if (flight!=null) result.put("flight",flight.progress());
        else if (flightEvidence!=null) result.put("flight",flightEvidence);
        if (passageEvidence!=null) result.put("passageExit",passageEvidence);
        else if (passageExit!=null) result.put("passageExit",passageExit.progress());
        return result;
    }
    @Override public void cancel() {
        if (!settled) {
            recordTrip("interrupted","ROUTE_INTERRUPTED");
            settled=true;
        }
        stopLeg();
        if (precision!=null) precision.cancel();
        if(passageExit!=null) passageExit.cancel();
        if(discovery!=null) discovery.close();
        if(destinationWindow!=null) destinationWindow.close();
    }
    private void stopLeg() {
        if(navigation!=null) navigation.cancel();
        if(netherCrossing!=null) netherCrossing.cancel();
        if(flight!=null) flight.cancel();
        body.stop();
    }
}
