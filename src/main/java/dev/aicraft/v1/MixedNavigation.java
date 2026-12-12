package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;

/** Tries ground navigation first, then probes bounded takeoff/landing pairs from reachable samples. */
final class MixedNavigation implements Work {
    private record Crossing(BlockPos from,BlockPos to,String method) {}

    private final RobotBody body;
    private final BlockPos target, origin;
    private final Navigation.Mode mode;
    private final String expected;
    private final int radius, vertical, rocketBudget;
    private final boolean allowElytra;
    private final Set<Crossing> tried=new HashSet<>();
    private final Queue<Crossing> candidates=new ArrayDeque<>();
    private final List<Map<String,Object>> transfers=new ArrayList<>();
    private final Map<String,Object> assessment=new LinkedHashMap<>();
    private Navigation walking;
    private Navigation approach;
    private TravelWork transfer;
    private PrecisionElytra precision;
    private Crossing selected;
    private int pearls, rockets, replans, approachAttempts;
    private boolean preferFlight;
    private boolean preferredTransfer;
    private String groundResult="";
    private Object groundEvidence=Map.of();

    static MixedNavigation create(RobotBody body,JsonObject args,Navigation.Mode mode,String expected,int radius,int vertical) {
        int pearls=args.has("maxPearls")?Tools.integer(args.get("maxPearls"),"maxPearls",0,4):0;
        int rockets=FlightRockets.budget(body.player(),args);
        boolean elytra=args.has("allowElytra")?Tools.bool(args,"allowElytra"):rockets>0;
        return new MixedNavigation(body,Tools.position(args,"pos"),mode,expected,radius,vertical,pearls,rockets,elytra);
    }
    private MixedNavigation(RobotBody body,BlockPos target,Navigation.Mode mode,String expected,
                            int radius,int vertical,int pearls,int rockets,boolean allowElytra) {
        this.body=body;
        this.target=target;
        this.mode=mode;
        this.expected=expected;
        this.radius=radius;
        this.vertical=vertical;
        this.pearls=pearls;
        this.rockets=rockets;
        rocketBudget=rockets;
        this.allowElytra=allowElytra;
        origin=body.player().blockPosition();
        preferFlight=allowElytra && rockets>0 && mode==Navigation.Mode.FEET && origin.distSqr(target)>=56*56;
        walking=ground();
    }
    private Navigation ground() {
        return new Navigation(body,target,mode,expected,null,radius,vertical).captureSamples().exploreFrontier();
    }
    @Override public Receipt tick() {
        if (preferFlight) {
            preferFlight=false;
            var actor=body.player();
            var crossing=new Crossing(actor.blockPosition(),target,"elytra");
            var flight=pilot(crossing,rockets);
            if (actor.onGround() && flight.preview(crossing.from()).equals("OPEN_CORRIDOR_AVAILABLE")) {
                walking.cancel();
                walking=null;
                selected=crossing;
                transfer=flight;
                preferredTransfer=true;
                tried.add(crossing);
            }
        }
        if (walking!=null) {
            var result=walking.tick();
            if(result==null) return null;
            groundResult=result.code();
            groundEvidence=result.evidence();
            if(result.state().equals("verified")) return Receipt.verified(report(result.evidence()));
            if(!Set.of("NO_ROUTE","NO_NEW_PREFIX","UNLOADED_FRONTIER","SEARCH_BUDGET","NAVIGATION_STALLED","NO_INTERACTION_STANCE","SEGMENT_BUDGET").contains(result.code())
                    || replans++>=4) return failure(result.code(),result.evidence());
            queueCrossings(walking);
            walking=null;
            return null;
        }
        if (precision!=null) {
            var result=precision.tick();
            if (result==null) return null;
            rockets-=precision.rocketsUsed();
            boolean moved=precision.launched();
            if (moved) transfers.add(Map.of("method","elytra","from",WorldAccess.coords(selected.from()),
                    "aimedAt",WorldAccess.coords(selected.to()),"result",result));
            precision.cancel();
            precision=null;
            selected=null;
            if (!body.player().onGround()) return failure("LANDING_NOT_CONFIRMED",result.evidence());
            if (moved) { candidates.clear(); walking=ground(); }
            return null;
        }
        if(approach!=null) {
            var result=approach.tick();
            if(result==null) return null;
            approach=null;
            if(!result.state().equals("verified")) { selected=null; return null; }
            transfer=pilot(selected,rockets);
            return null;
        }
        if(transfer!=null) {
            var result=transfer.tick();
            if(result==null) return null;
            if(transfer.launched()) {
                if(selected.method().equals("pearl")) pearls--;
                rockets-=transfer.rocketsUsed();
                transfers.add(Map.of("method",selected.method(),"from",WorldAccess.coords(selected.from()),
                        "aimedAt",WorldAccess.coords(selected.to()),"result",result));
            }
            transfer.cancel();
            boolean moved=transfer.launched();
            boolean resumeGround=preferredTransfer;
            preferredTransfer=false;
            transfer=null;
            selected=null;
            if(result.code().equals("EFFECT_UNCONFIRMED")) return failure(result.code(),result.evidence());
            if(moved || resumeGround) {
                if(!body.player().onGround()) return failure("LANDING_NOT_CONFIRMED",result.evidence());
                candidates.clear();
                walking=ground();
            }
            return null;
        }
        return probeNext();
    }
    private void queueCrossings(Navigation ground) {
        var actor=body.player();
        var feet=actor.blockPosition();
        candidates.clear();
        assessment.clear();
        var starts=new LinkedHashSet<BlockPos>();
        starts.add(feet);
        starts.addAll(ground.reachableSamples());
        var landings=ground.stances().stream().sorted(Comparator.comparingDouble(p->p.distSqr(target)))
                .limit(6).toList();
        for(var start:starts) {
            if(!WorldAccess.standable(actor.level(),actor,start)) continue;
            for(var end:landings) {
                double distance=start.distSqr(end);
                if(distance>=16 && distance<=48*48) add(start,end,"pearl");
                if(distance>=12*12 && distance<=160*160) add(start,end,"elytra");
            }
        }
    }
    private void add(BlockPos start,BlockPos end,String method) {
        var crossing=new Crossing(start,end,method);
        if(!tried.contains(crossing)) candidates.add(crossing);
    }
    private Receipt probeNext() {
        var crossing=candidates.poll();
        if(crossing==null || approachAttempts>=12) return failure(groundResult,groundEvidence);
        boolean pearl=crossing.method().equals("pearl");
        boolean permitted=pearl ? pearls>0 : allowElytra;
        int previewRockets=permitted?rockets:Math.max(1,rockets);
        var probe=pilot(crossing,previewRockets);
        String status=probe.preview(crossing.from());
        if (!pearl && permitted && crossing.from().equals(body.player().blockPosition())
                && !status.equals("OPEN_CORRIDOR_AVAILABLE") && probe.precisionCandidate()) {
            selected=crossing;
            tried.add(crossing);
            precision=PrecisionElytra.local(body,crossing.to(),2,rockets,false);
            assessment.put("elytra",Map.of("status","PRECISION_CORRIDOR_CANDIDATE","permitted",true));
            return null;
        }
        boolean viable=pearl ? status.equals("PREDICTED_LANDING_AVAILABLE") : status.equals("OPEN_CORRIDOR_AVAILABLE");
        String method=crossing.method();
        if(!assessment.containsKey(method) || viable)
            assessment.put(method,Map.of("status",status,"permitted",permitted,
                    "from",WorldAccess.coords(crossing.from()),"landing",WorldAccess.coords(crossing.to())));
        if(!viable || !permitted) {
            if(viable) candidates.removeIf(c->c.method().equals(method));
            return null;
        }
        tried.add(crossing);
        approachAttempts++;
        selected=crossing;
        approach=new Navigation(body,crossing.from(),Navigation.Mode.FEET,null);
        return null;
    }
    private TravelWork pilot(Crossing crossing,int rocketBudget) {
        return new TravelWork(body,crossing.to(),crossing.method(),2,rocketBudget);
    }
    private Map<String,Object> report(Object detail) {
        var actor=body.player();
        var result=new LinkedHashMap<String,Object>(Map.of("target",WorldAccess.coords(target),"feet",WorldAccess.coords(actor.blockPosition()),
                "fromFeet",WorldAccess.coords(origin),"blocksMoved",Math.sqrt(actor.blockPosition().distSqr(origin)),
                "dimension",WorldAccess.dimension(actor.level()),"groundResult",groundResult,"detail",detail,
                "transfers",List.copyOf(transfers),"alternatives",Map.copyOf(assessment)));
        FlightRockets.report(result,actor,rocketBudget,rockets-(precision!=null?precision.rocketsUsed():transfer==null?0:transfer.rocketsUsed()));
        return result;
    }
    private Receipt failure(String code,Object detail) {
        return transfers.isEmpty() && body.player().blockPosition().equals(origin) ? Receipt.blocked(code,report(detail))
                : Receipt.partial(code,report(detail));
    }
    @Override public Object progress() {
        return report(precision!=null?precision.progress():transfer==null?Map.of():transfer.progress());
    }
    @Override public boolean yieldForDefense() {
        if(precision!=null || transfer!=null) return false;
        cancel();
        candidates.clear();
        approach=null; selected=null; walking=ground();
        return true;
    }
    @Override public void cancel() {
        if(precision!=null) precision.cancel();
        if(walking!=null) walking.cancel();
        if(approach!=null) approach.cancel();
        if(transfer!=null) transfer.cancel();
    }
}
