package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;

/** An explicit, single server-side game action. Never changes the idle defense policy. */
final class EntityAction implements Work {
    private final RobotBody body;
    private final ServerPlayer actor;
    private final UUID id;
    private final boolean ranged;
    private final String item;
    private final Map<String,Object> evidence=new LinkedHashMap<>();
    private Navigation move;
    private HandInventory.Temporary swap;
    private Entity target;
    private int elapsed,observing;
    private float before;
    private boolean using;
    EntityAction(RobotBody b,JsonObject args,boolean ranged){
        body=b;actor=b.player();id=UUID.fromString(Tools.string(args,"entity",36));this.ranged=ranged;
        item=args.has("item")?Tools.optionalId(args,"item"):"minecraft:bow";
        if(ranged && !Set.of("minecraft:bow","minecraft:crossbow").contains(item))throw new IllegalArgumentException("INVALID_RANGED_ITEM");
        evidence.put("entity",id.toString());
    }
    private float health(){return target instanceof LivingEntity e?e.getHealth()+e.getAbsorptionAmount():target.isAlive()?1:0;}
    private Receipt observed(){
        boolean gone=target.isRemoved();
        boolean defeated=target instanceof LivingEntity living?living.isDeadOrDying():target.getRemovalReason()==Entity.RemovalReason.KILLED;
        boolean changed=defeated||!gone && health()<before;
        evidence.put("removed",gone);evidence.put("defeated",defeated);evidence.put("observedDamage",changed);
        if(!gone)evidence.put("after",health());
        if(changed)return Receipt.verified(evidence);
        if(!gone && ++observing<=60 && ranged)return null;
        return Receipt.partial("HIT_UNCONFIRMED",evidence);
    }
    public Receipt tick(){
        if(observing>0)return observed();
        if(++elapsed>180)return Receipt.blocked("ENTITY_ACTION_TIMEOUT",evidence);
        var w=actor.level();target=w.getEntity(id);
        if(target==null||!target.isAlive()||actor.distanceToSqr(target)>32*32)return Receipt.blocked("ENTITY_NOT_NEARBY");
        if(target instanceof Player || !(target instanceof Mob || target instanceof EndCrystal) || target.hasCustomName()
                ||target instanceof TamableAnimal pet && pet.isTame() || target instanceof net.minecraft.world.entity.npc.villager.AbstractVillager
                ||target instanceof Mob mob && WorldGuard.protectedMob(mob) ||MachineAccess.near(w,target.blockPosition(),20)
                ||WorldGuard.nearCircuit(w,target.blockPosition(),2))return Receipt.blocked("ENTITY_PROTECTED");
        Entity part=target instanceof EnderDragon dragon?dragon.head:target;
        boolean visible=WorldAccess.loadedRay(w,actor.getEyePosition(),part.getEyePosition())&&actor.hasLineOfSight(part);
        if(!visible||!ranged&&!actor.isWithinEntityInteractionRange(part,0)){
            if(using)return Receipt.blocked("TARGET_MOVED");
            if(move==null)move=new Navigation(body,part.blockPosition(),Navigation.Mode.NEAR,null).traversalOnly();
            var r=move.tick();if(r==null)return null;
            move.cancel();move=null;
            return r.state().equals("verified")?Receipt.blocked("ENTITY_OUT_OF_REACH"):r;
        }
        if(move!=null){move.cancel();move=null;}
        if(actor.containerMenu!=actor.inventoryMenu||!using&&actor.isUsingItem())return Receipt.blocked("BODY_BUSY");
        body.lookAt(part.getBoundingBox().getCenter());
        before=health();evidence.put("before",before);
        if(!ranged){
            if(!part.isAttackable()||PortableStorage.reserved(actor.getMainHandItem()))return Receipt.blocked("CANNOT_INTERACT");
            if(actor.getAttackStrengthScale(0)<.98f)return null;
            actor.attack(part);
            actor.swing(InteractionHand.MAIN_HAND,net.minecraft.world.item.component.SwingAnimation.DEFAULT,true);
        }else{
            if(swap==null)swap=new HandInventory.Temporary(body,item);
            var stack=actor.getMainHandItem();
            if(!swap.ready()||!item.equals(WorldAccess.item(stack)))return Receipt.blocked("ITEM_NOT_HELD");
            boolean crossbow=stack.is(Items.CROSSBOW);
            if(!using){
                boolean loaded=crossbow && CrossbowItem.isCharged(stack);
                var r=actor.gameMode.useItem(actor,w,stack,InteractionHand.MAIN_HAND);
                using=actor.isUsingItem();
                if(!r.consumesAction()||!loaded&&!using)return Receipt.blocked("RANGED_USE_REFUSED");
                if(using)return null;
            }else{
                if(!actor.isUsingItem()||actor.getUseItem()!=stack)return Receipt.blocked("ITEM_USE_INTERRUPTED");
                if(actor.getTicksUsingItem()<(crossbow?CrossbowItem.getChargeDuration(stack,actor):20))return null;
                actor.releaseUsingItem();using=false;
                if(crossbow){if(!CrossbowItem.isCharged(stack))return Receipt.blocked("LOAD_FAILED");return null;}
            }
        }
        observing=1;return observed();
    }
    public List<String> recoveryEntities(){return List.of(id.toString());}
    public Object progress(){return evidence;}
    public void cancel(){
        if(move!=null)move.cancel();
        if(using&&actor.isUsingItem())actor.stopUsingItem();
        if(swap!=null)swap.close();
    }
}
