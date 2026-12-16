package dev.aicraft.v1;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.util.Prediction;

/** The marker belongs to the ground entity, never to its contents. */
public final class Discard {
    private static final String TAG="aicraft:discarded";
    public static boolean marked(ItemEntity drop){return drop.entityTags().contains(TAG);}
    private record Thrown(java.util.UUID owner,long until){}
    private static final java.util.Map<ItemEntity,Thrown> recentlyThrown=java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    static void justThrown(ItemEntity drop,ServerPlayer actor){
        recentlyThrown.put(drop,new Thrown(actor.getUUID(),actor.level().getGameTime()+200));
    }
    public static boolean recent(ItemEntity drop){
        var entry=recentlyThrown.get(drop);
        return entry!=null&&drop.level().getGameTime()<entry.until;
    }
    public static boolean skipPickup(ItemEntity drop,ServerPlayer actor){
        var entry=recentlyThrown.get(drop);
        return entry!=null&&entry.owner.equals(actor.getUUID())&&recent(drop);
    }
    static boolean toss(ServerPlayer actor,int slot,int amount){
        var inv=actor.getInventory();var s=inv.getItem(slot);
        if(amount<1||amount>s.getCount())return false;
        var drop=actor.drop(s.copyWithCount(amount),false,Prediction.SERVER_ONLY);
        if(drop==null)return false;
        if(!drop.addTag(TAG)){drop.discard();return false;}
        inv.removeItem(slot,amount);inv.setChanged();return true;
    }
}
