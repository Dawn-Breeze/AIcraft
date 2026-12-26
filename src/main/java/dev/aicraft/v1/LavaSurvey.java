package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.attribute.EnvironmentAttributes;

/** Local, loaded-only survey. A shore sightline does not certify an approach path. */
final class LavaSurvey implements Work {
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos center,origin,toward;
    private final Map<BlockPos,Integer> shore=new LinkedHashMap<>();
    private final ArrayDeque<BlockPos> frontier=new ArrayDeque<>();
    private final List<BlockPos> surface=new ArrayList<>();
    private final List<Map<String,Object>> contacts=new ArrayList<>();
    private int scanned,unloaded,lava,examined;
    private boolean sorted;
    LavaSurvey(RobotBody body,JsonObject args){
        this.body=body;
        actor=body.player();world=actor.level();origin=actor.blockPosition().immutable();
        center=args.has("pos")?Tools.position(args,"pos"):origin;
        toward=args.has("toward")?Tools.position(args,"toward"):center;
        if(dryLanding(actor,origin)){
            frontier.add(origin);
            shore.put(origin,0);
        }
        if(center.distSqr(origin)>64*64 || !world.getWorldBorder().isWithinBounds(center))
            throw new IllegalArgumentException("SURVEY_OUT_OF_RANGE");
    }

    static boolean dryLanding(ServerPlayer p,BlockPos feet){
        var world=p.level();
        return world.getWorldBorder().isWithinBounds(feet)
                && SafeExcavation.safeStanding(world,p,feet)
                && !MachineAccess.protectedAt(world,feet);
    }

    // A bounded local dry-land component, not a substitute for the navigation executor.
    private void expandShore(){
        for(int i=0;i<20&&!frontier.isEmpty()&&shore.size()<256;i++){
            var from=frontier.removeFirst();
            int depth=shore.get(from);
            if(depth>=20)continue;
            for(var dir:Direction.Plane.HORIZONTAL){
                for(int dy=0;dy<3;dy++){
                    var next=from.relative(dir).offset(0,dy==2?-1:dy,0);
                    if(shore.containsKey(next)||Math.abs(next.getY()-origin.getY())>4||
                            Math.abs(next.getX()-origin.getX())>12||Math.abs(next.getZ()-origin.getZ())>12
                            || !dryLanding(actor,next))continue;
                    if(dy!=0){
                        var head=WorldAccess.state(world,(dy==1?from:next).above(2));
                        if(head==null||!head.isAir())continue;
                    }
                    shore.put(next,depth+1);
                    frontier.addLast(next);
                    if(shore.size()>=256)return;
                }
            }
        }
    }
    private void probe(BlockPos source){
        var state=WorldAccess.state(world,source);
        if(state==null || !state.getFluidState().is(FluidTags.LAVA) || !state.getFluidState().isSource()
                || !world.mayInteract(actor,source)||!WorldGuard.risk(world,source).isEmpty())return;
        BlockPos stance=null;
        boolean direct=dryLanding(actor,origin)&&PlayerUse.sourceContact(actor,source,actor.getEyePosition())!=null;
        if(direct)stance=origin;
        double best=Double.MAX_VALUE;
        if(!direct)for(var cursor:BlockPos.betweenClosed(source.offset(-3,0,-3),source.offset(3,2,3))){
            var at=cursor.immutable();
            double cost=shore.getOrDefault(at,1000)+at.distSqr(origin)*0.01;
            if(cost>=best||at.equals(origin)||!dryLanding(actor,at))continue;
            var eye=Vec3.atBottomCenterOf(at).add(0,actor.getEyeHeight(),0);
            if(PlayerUse.sourceContact(actor,source,eye)==null)continue;
            stance=at;best=cost;
        }
        if(stance==null)return;
        var row=new LinkedHashMap<String,Object>();
        row.put("source",WorldAccess.coords(source));
        row.put("stance",WorldAccess.coords(stance));
        row.put("direct",direct);
        if(shore.containsKey(stance))row.put("dryStepsEstimate",shore.get(stance));
        var bed=WorldAccess.state(world,source.below());
        row.put("bedSolid",SafeExcavation.dry(bed)&&bed.isFaceSturdy(world,source.below(),Direction.UP)
                && !(bed.getBlock() instanceof net.minecraft.world.level.block.FallingBlock));
        if(!world.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES,source.above()))
            row.put("containment",ObsidianCast.inspect(body,source));
        contacts.add(row);
    }

    public Receipt tick(){
        if(!body.online()||body.player()!=actor||actor.level()!=world||!origin.equals(actor.blockPosition()))
            return Receipt.blocked("SURVEY_ORIGIN_CHANGED");
        expandShore();
        int total=17*17*9;
        for(int end=Math.min(total,scanned+512);scanned<end;scanned++){
            var at=center.offset(scanned%17-8,scanned/289-4,scanned/17%17-8);
            var state=WorldAccess.state(world,at);
            if(state==null||!world.getWorldBorder().isWithinBounds(at)){unloaded++;continue;}
            var fluid=state.getFluidState();
            if(!fluid.is(FluidTags.LAVA))continue;
            lava++;
            var top=WorldAccess.state(world,at.above());
            if(fluid.isSource()&&top!=null&&top.isAir())surface.add(at);
        }
        if(scanned<total||!frontier.isEmpty()&&shore.size()<256)return null;
        if(!sorted){
            surface.sort(Comparator.comparingDouble(p->p.distSqr(origin)));
            sorted=true;
        }
        int limit=Math.min(surface.size(),48);
        // Spread probes across the surface instead of spending every probe over the deep centre.
        for(int n=0;n<3 && examined<limit && contacts.size()<5;n++){
            int index=surface.size()<=48||examined<16?examined:16+(examined-16)*(surface.size()-16)/32;
            examined++;
            probe(surface.get(index));
        }
        if(examined<limit&&contacts.size()<5)return null;
        var result=new LinkedHashMap<String,Object>();
        result.put("dimension",WorldAccess.dimension(world));
        result.put("center",WorldAccess.coords(center));
        result.put("feet",WorldAccess.coords(origin));
        result.put("unobserved",unloaded);
        result.put("lavaCells",lava);
        result.put("surfaceSources",surface.size());
        result.put("probed",examined);
        result.put("partial",unloaded>0||examined<surface.size());
        contacts.sort(Comparator.comparingInt(row->Boolean.TRUE.equals(row.get("direct"))?0:
                (int)row.getOrDefault("dryStepsEstimate",1000)));
        result.put("contacts",contacts);
        result.put("dryCells",shore.size());
        result.put("toward",WorldAccess.coords(toward));
        var waypoint=shore.keySet().stream().filter(p->p.distSqr(toward)<origin.distSqr(toward))
                .min(Comparator.comparingDouble(p->p.distSqr(toward)+shore.get(p)*0.1));
        waypoint.ifPresent(p->result.put("dryWaypoint",WorldAccess.coords(p)));
        boolean evaporates=world.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES,center);
        result.put("waterEvaporates",evaporates);
        if(!evaporates && lava>0 && origin.distSqr(center)<=16*16){
            var candidate=ObsidianCast.nearbySite(body);
            if(candidate!=null)result.put("nearbyDryMold",candidate);
        }
        var banks=new ArrayList<List<Integer>>();
        var bridges=new ArrayList<Map<String,Object>>();
        for(var dir:Direction.Plane.HORIZONTAL){
            for(int n=1;n<=9;n++){
                var at=origin.relative(dir,n);
                if(!dryLanding(actor,at))continue;
                banks.add(WorldAccess.coords(at));
                if(n>1 && SafePlacement.crossingIssue(body,origin,dir,n-1)==null)
                    bridges.add(Map.of("direction",dir.getName(),"steps",n-1,"landing",WorldAccess.coords(at)));
                break;
            }
        }
        result.put("nearbyDryFeet",banks);
        result.put("shortCrossings",bridges);
        result.put("advice",evaporates?"此处水蒸发。沿干岸绕行或高处开干燥通道，禁止水冷。":
                "优先干岸取源，在附近干地准备可复用模具。普通池面不满足围挡时勿直接倒水。");
        result.put("limits","站位只确认射线，未证明路线。短桥从当前脚位起，需另核材料与建造授权。");
        return Receipt.verified(result);
    }
}
