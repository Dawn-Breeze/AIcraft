package dev.aicraft.v1;

import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;

/** Verify the interaction itself. Product, destination and delivery have separate receipts. */
final class UseEvidence {
    private final ServerPlayer actor;
    private final ItemStack item;
    private final int count,food;
    private final boolean cooling;
    private final Set<String> effects=new TreeSet<>();
    private final Set<UUID> existing=new HashSet<>();
    private final long tick;
    UseEvidence(ServerPlayer p,ItemStack stack){
        actor=p;item=stack.copy();count=uses();food=p.getFoodData().getFoodLevel();
        tick=p.level().getGameTime();
        cooling=!stack.isEmpty()&&p.getCooldowns().isOnCooldown(stack);
        effects.addAll(status());
        for(var e:owned())existing.add(e.getUUID());
    }
    private int uses(){return item.isEmpty()?0:actor.getStats().getValue(Stats.ITEM_USED.get(item.getItem()));}
    private Set<String> status(){
        var list=new TreeSet<String>();
        for(var effect:actor.getActiveEffects())list.add(effect.getEffect().getRegisteredName()+"/"+effect.getAmplifier());
        return list;
    }
    private List<Projectile> owned(){
        return actor.level().getEntitiesOfClass(Projectile.class,actor.getBoundingBox().inflate(10),
                p->p.isAlive()&&p.getOwner()==actor);
    }
    boolean confirm(Map<String,Object> receipt){
        if(item.isEmpty())return false;
        int change=uses()-count;
        boolean started=!cooling&&actor.getCooldowns().isOnCooldown(item);
        var newEffects=status();newEffects.removeAll(effects);
        if(!newEffects.isEmpty())receipt.put("observedEffects",newEffects);
        int nutrition=actor.getFoodData().getFoodLevel()-food;
        if(nutrition!=0)receipt.put("foodChange",nutrition);
        if(change>0)receipt.put("usedCount",change);
        if(started)receipt.put("cooldownStarted",true);
        boolean generated=false;
        if(actor.level().getGameTime()-tick<=2){
            for(var e:owned())if(e.tickCount<=2&&!existing.contains(e.getUUID())){
                receipt.put("ownProjectile",e.getUUID().toString());
                generated=true;break;
            }
        }
        // Hunger and status changes alone may come from another entity.
        boolean confirmed=change>0||started||generated;
        if(confirmed)receipt.put("interactionConfirmed",true);
        return confirmed;
    }
}
