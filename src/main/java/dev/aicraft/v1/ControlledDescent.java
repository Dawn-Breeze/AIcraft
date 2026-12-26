package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;

/** One lower stance per request. No teleport, damage suppression or direct world writes. */
final class ControlledDescent implements Work {
    private final RobotBody body;
    private final boolean allowBreak;
    private final int damageBudget;
    private final BlockPos start;
    private Navigation walk;
    private BreakWork mining;
    private BlockPos origin,landing,opening;
    private boolean falling,opened,aligned;
    private int ticks,approachTicks;
    private String method="walk";
    private Receipt openFailure;
    private Object walkFailure;
    boolean supportedForCut(){
        var a=body.player();
        return opening!=null && mayOpen(opening) && RespawnDescent.canopy(a.level(),a,origin);
    }

    ControlledDescent(RobotBody body,JsonObject args){
        this.body=body;
        allowBreak=args.has("allowBreak")&&Tools.bool(args,"allowBreak");
        damageBudget=args.has("maxDamage")?Tools.integer(args.get("maxDamage"),"maxDamage",0,10):0;
        start=body.player().blockPosition();
        var sites=RespawnDescent.candidates(null,body);
        if(!sites.isEmpty())walk=RespawnDescent.walk(body,sites);
    }
    private boolean ready(){
        var a=body.player();
        return a.onGround()&&!a.isPassenger()&&!a.isFallFlying()&&!a.isInWater()&&!a.isOnFire()
                &&a.getHealth()>0&&a.containerMenu==a.inventoryMenu;
    }
    private boolean affordable(int distance){
        var a=body.player();
        double safe=Math.min(3,a.getAttributeValue(Attributes.SAFE_FALL_DISTANCE));
        double multiplier=Math.max(1,a.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER));
        double damage=Math.ceil(Math.max(0,distance-safe)*multiplier);
        return damage<=damageBudget&&(damage==0||a.getHealth()-damage>=8);
    }
    private boolean clear(BlockPos at){
        var w=body.player().level();
        var s=WorldAccess.state(w,at);
        return s!=null&&s.isAir()&&!MachineAccess.protectedAt(w,at);
    }
    // Test an air column, optionally ignoring exactly one authorized, still-intact floor block.
    private BlockPos probe(BlockPos column,BlockPos remove){
        var a=body.player();
        var w=a.level();
        if(!clear(column)||!clear(column.above()))return null;
        for(int d=1;d<=14;d++){
            var p=column.below(d);
            if(!p.equals(remove)&&!clear(p)){
                // Use only shallow, passable water with a checked floor and an open exit.
                if(remove==null&&d>1&&WaterWork.wading(a,p)&&clear(p.above())
                        &&WorldGuard.risk(w,p.below()).isEmpty()&&affordable(d))return p;
                return null;
            }
            if(!affordable(d))return null;
            if(clear(p.below())||remove==null&&WaterWork.wading(a,p.below()))continue;
            var support=WorldAccess.state(w,p.below());
            if(support==null||MachineAccess.protectedAt(w,p.below())||!SafeExcavation.dry(support)
                    ||!support.isFaceSturdy(w,p.below(),Direction.UP)||support.hasBlockEntity()
                    ||support.getBlock() instanceof net.minecraft.world.level.block.FallingBlock
                    ||WorldGuard.circuit(support))return null;
            if(remove==null&&!SafeExcavation.safeStanding(w,a,p))return null;
            return p;
        }
        return null;
    }
    private boolean authorized(BlockPos p){
        var a=body.player();
        var s=WorldAccess.state(a.level(),p);
        return allowBreak&&s!=null&&(SafeExcavation.natural(s)||s.is(BlockTags.LEAVES))
                &&WorldGuard.risk(a.level(),p).isEmpty()
                &&AICraft.partner(a)!=null&&!AICraft.partner(a).places().placed(WorldAccess.dimension(a.level()),p)
                &&SafeExcavation.safeToOpen(a.level(),a,p,s);
    }
    private boolean centered(){
        var a=body.player();
        return Math.abs(a.getX()-origin.getX()-.5)<.16&&Math.abs(a.getZ()-origin.getZ()-.5)<.16
                &&a.getDeltaMovement().horizontalDistance()<.025;
    }
    boolean mayOpen(BlockPos p){
        return p.equals(opening)&&ready()&&centered()&&origin.equals(body.player().blockPosition())
                &&authorized(p)&&landing.equals(probe(p.above(),p))&&LocalDefense.threats(body,null).isEmpty();
    }
    private void choose(){
        // Prefer the smallest drop, then a free edge, then a step cut from the side.
        for(var direction:Direction.Plane.HORIZONTAL){
            var column=origin.relative(direction);
            var dest=probe(column,null);
            if(dest!=null&&(landing==null||dest.getY()>landing.getY())){
                landing=dest;method="edge";
            }
        }
        if(!allowBreak)return;
        for(var direction:Direction.Plane.HORIZONTAL){
            var p=origin.relative(direction).below();
            if(!authorized(p))continue;
            var dest=probe(p.above(),p);
            if(dest!=null&&(landing==null||dest.getY()>landing.getY())){
                landing=dest;opening=p;method="step";
            }
        }
        var p=origin.below();
        if(authorized(p)){
            var dest=probe(origin,p);
            if(dest!=null&&(landing==null||dest.getY()>landing.getY())){
                landing=dest;opening=p;method="support";
            }
        }
    }
    private void halt(){body.input(0,0,false,false,false,false,false);}
    private Receipt finish(String code){
        cancel();
        var feet=body.player().blockPosition();
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("feet",WorldAccess.coords(feet));evidence.put("method",method);
        evidence.put("excavated",opened&&(openFailure==null||openFailure.state().equals("verified"))?1:0);evidence.put("drop",start.getY()-feet.getY());
        if(code!=null&&walkFailure!=null)evidence.put("walk",walkFailure);
        if(openFailure!=null){
            evidence.put("cause",openFailure.state().equals("verified")?"OPENING_NOT_CLEAR":openFailure.code());
            evidence.put("breakResult",openFailure.evidence());
            evidence.put("opening",WorldAccess.coords(opening));
            evidence.put("openingClear",clear(opening));
        }
        return code==null?Receipt.verified(evidence):opened?Receipt.partial(code,evidence):Receipt.blocked(code,evidence);
    }
    public Receipt tick(){
        var a=body.player();
        if(!body.online()||!a.isAlive())return finish("BODY_UNAVAILABLE");
        if(++ticks>800)return finish("DESCENT_TIMEOUT");
        if(walk!=null){
            var result=walk.tick();
            if(result==null)return null;
            walkFailure=result.evidence();
            walk.cancel();walk=null;
            if(ready()&&a.blockPosition().getY()<start.getY()&&SafeExcavation.safeStanding(a.level(),a,a.blockPosition()))
                return finish(null);
            if(!a.blockPosition().equals(start))return finish("DESCENT_REASSESS");
        }
        if(falling){
            halt();
            if(a.blockPosition().equals(landing)&&WaterWork.wading(a,landing)&&a.isInWater())return finish(null);
            if(!a.onGround())return null;
            if(a.blockPosition().equals(landing)&&SafeExcavation.safeStanding(a.level(),a,landing))return finish(null);
            if(a.blockPosition().equals(origin)&&opened&&approachTicks++<5)return null;
            return finish("LANDING_CHANGED");
        }
        if(landing!=null&&(!a.onGround()||a.blockPosition().equals(landing))){falling=true;halt();return null;}
        if(!ready()||!LocalDefense.threats(body,null).isEmpty())return finish("DESCENT_NEEDS_STANCE");
        if(origin==null){
            origin=a.blockPosition();
            if(!origin.equals(start)||MachineAccess.protectedAt(a.level(),origin)
                    ||Math.abs(a.getY()-origin.getY())>.01)return finish("DESCENT_UNSAFE_START");
            choose();
            if(landing==null)return finish("NO_SAFE_DESCENT");
        }
        if(!aligned){
            if(!centered()){
                if(++approachTicks>40||!a.blockPosition().equals(origin))return finish("DESCENT_NOT_CENTERED");
                body.lookAt(Vec3.atCenterOf(origin).add(0,1,0));
                body.input(.4f,0,false,true,false,false,false);
                return null;
            }
            aligned=true;
            approachTicks=0;
        }
        if(opening!=null&&!opened){
            halt();
            if(mining==null){
                if(!mayOpen(opening))return finish("DESCENT_CHANGED");
                mining=new BreakWork(body,List.of(opening),null,WorldAccess.id(WorldAccess.state(a.level(),opening)),
                        HandInventory.Mining.AUTO).descending(this);
            }
            var result=mining.tick();
            if(result==null)return null;
            mining.cancel();mining=null;
            if(!result.state().equals("verified")||!clear(opening)){
                openFailure=result;
                opened=result.state().equals("verified")||clear(opening);
                return finish("DESCENT_OPEN_FAILED");
            }
            opened=true;approachTicks=0;
            if(opening.equals(origin.below())){falling=true;return null;}
        }
        var edge=new BlockPos(landing.getX(),origin.getY(),landing.getZ());
        if(++approachTicks>35||!landing.equals(probe(edge,null))
                ||(!a.blockPosition().equals(origin)&&!a.blockPosition().equals(edge)))return finish("DESCENT_PATH_CHANGED");
        body.lookAt(Vec3.atCenterOf(edge).add(0,1,0));
        // Release input as soon as the footprint clears the edge to avoid overshooting.
        if(a.position().distanceToSqr(Vec3.atBottomCenterOf(edge))<.0225)halt();
        else body.input(.52f,0,false,false,false,false,false);
        return null;
    }
    public void cancel(){
        if(walk!=null)walk.cancel();
        if(mining!=null)mining.cancel();
        halt();
    }
}
