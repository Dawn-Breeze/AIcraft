package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;

/** Observations are advisory. Only an explicit machine profile grants access. */
public final class WorldGuard {
    private record Sample(BlockPos origin,long tick,boolean stationary){}
    private static final Map<Mob,Sample> motion=new WeakHashMap<>();
    public static void placed(ServerPlayer actor,BlockPos p,BlockState state){
        var partner=AICraft.partner(actor);
        if(partner==null)return;
        partner.facilities.forget(actor.level(),p);
        if(partner.owns(actor))return;
        partner.audit("world/placement",Map.of("dimension",WorldAccess.dimension(actor.level()),
                "pos",WorldAccess.coords(p),"block",WorldAccess.id(state)));
    }
    static void forgetPlacement(ServerPlayer actor,BlockPos p){
        var partner=AICraft.partner(actor);
        String dim=WorldAccess.dimension(actor.level());
        if(partner!=null&&partner.places().placed(dim,p))
            partner.audit("world/placement",Map.of("dimension",dim,"pos",WorldAccess.coords(p),"block",""));
    }
    static boolean circuit(BlockState state){
        if(state==null)return false;
        var b=state.getBlock();
        return b instanceof DiodeBlock||b==Blocks.REDSTONE_WIRE||b instanceof LeverBlock
            ||b instanceof RedstoneTorchBlock||b instanceof ObserverBlock||b instanceof DispenserBlock
            ||b instanceof HopperBlock||b instanceof RedstoneLampBlock||b instanceof CrafterBlock
            ||b==Blocks.PISTON||b==Blocks.STICKY_PISTON||b==Blocks.PISTON_HEAD
            ||b==Blocks.MOVING_PISTON||b==Blocks.REDSTONE_BLOCK||b==Blocks.DAYLIGHT_DETECTOR
            ||b==Blocks.TARGET||b==Blocks.NOTE_BLOCK||b==Blocks.TRIPWIRE_HOOK
            ||b instanceof ButtonBlock||b instanceof BasePressurePlateBlock
            ||b==Blocks.DETECTOR_RAIL||b==Blocks.ACTIVATOR_RAIL||b==Blocks.POWERED_RAIL
            ||b==Blocks.TRAPPED_CHEST||b instanceof LightningRodBlock||b instanceof CopperBulbBlock;
    }
    static boolean nearCircuit(ServerLevel w,BlockPos p,int r){
        for(var q:BlockPos.betweenClosed(p.offset(-r,-r,-r),p.offset(r,r,r)))
            if(circuit(WorldAccess.state(w,q)))return true;
        return false;
    }
    static String structure(ServerLevel w,BlockPos p){
        var chunk=w.getChunkSource().getChunkNow(p.getX()>>4,p.getZ()>>4);
        if(chunk==null)return "";
        var registry=w.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        for(var e:chunk.getAllReferences().entrySet()){
            var id=registry.getKey(e.getKey());
            if(id==null||!Set.of("ancient_city","jungle_pyramid").contains(id.getPath()))continue;
            for(long packed:e.getValue()){
                var startChunk=w.getChunkSource().getChunkNow((int)packed,(int)(packed>>>32));
                if(startChunk==null)continue;
                var start=startChunk.getAllStarts().get(e.getKey());
                if(start!=null&&start.isValid()&&start.getBoundingBox().isInside(p))return id.toString();
            }
        }
        return "";
    }
    static String risk(ServerLevel w,BlockPos p){
        if(MachineAccess.protectedAt(w,p))return "registered";
        if(MachineAccess.near(w,p,20))return "machine_buffer_20";
        if(nearCircuit(w,p,2)){
            String feature=structure(w,p);
            return feature.isEmpty()?"redstone_trace":"structure/"+feature;
        }
        var partner=AICraft.partner(w.getServer());
        if(partner!=null&&partner.places().placementWeight(w,p)>=3)return "player_build_cluster";
        return "";
    }
    static boolean denyBreak(ServerPlayer player,BlockPos p){
        var partner=AICraft.partner(player);
        if(partner==null||!partner.owns(player))return false;
        var reason=risk(player.level(),p);
        if(reason.isEmpty())return false;
        partner.audit("guard/break",Map.of("pos",WorldAccess.coords(p),"reason",reason));
        return true;
    }
    static boolean protectedMob(Mob mob){
        if(!(mob.level() instanceof ServerLevel w))return false;
        if(mob.hasCustomName()||mob.isPassenger()||MachineAccess.protectedAt(w,mob.blockPosition()))return true;
        boolean near=MachineAccess.near(w,mob.blockPosition(),20);
        boolean persistent=mob.isPersistenceRequired()||mob.requiresCustomPersistence();
        if(near&&(persistent||mob instanceof WitherBoss))return true;
        long now=w.getGameTime();
        var s=motion.get(mob);
        if(s==null||mob.blockPosition().distSqr(s.origin)>6||now<s.tick){
            s=new Sample(mob.blockPosition().immutable(),now,false);
            motion.put(mob,s);
        }
        if(!s.stationary&&now-s.tick>=80){
            s=new Sample(s.origin,s.tick,true);motion.put(mob,s);
        }
        if(near&&(s.stationary||mob.getTarget()==null&&mob.getDeltaMovement().horizontalDistanceSqr()<.004))return true;
        return (persistent||mob instanceof WitherBoss||near||s.stationary)&&nearCircuit(w,mob.blockPosition(),3);
    }
    public static boolean avoid(Mob mob,LivingEntity target){
        if(!(target instanceof ServerPlayer player)||player.level().isClientSide())return false;
        var partner=AICraft.partner(player);
        if(partner==null||!partner.owns(player)||!protectedMob(mob))return false;
        // General conservation of named mobs does not make the robot invisible to them outside facilities.
        return MachineAccess.near(player.level(),mob.blockPosition(),20)
            ||nearCircuit(player.level(),mob.blockPosition(),3);
    }
}
