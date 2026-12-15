package dev.aicraft.v1;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.util.Prediction;

/** The marker belongs to the ground entity, never to its contents. */
public final class Discard {
    private static final String TAG="aicraft:discarded";
    public static boolean marked(ItemEntity drop){return drop.entityTags().contains(TAG);}
    static boolean toss(ServerPlayer actor,int slot,int amount){
        var inv=actor.getInventory();var s=inv.getItem(slot);
        if(amount<1||amount>s.getCount())return false;
        var drop=actor.drop(s.copyWithCount(amount),false,Prediction.SERVER_ONLY);
        if(drop==null)return false;
        if(!drop.addTag(TAG)){drop.discard();return false;}
        inv.removeItem(slot,amount);inv.setChanged();return true;
    }
}
