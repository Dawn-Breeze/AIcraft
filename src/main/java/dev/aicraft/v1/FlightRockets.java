package dev.aicraft.v1;

import com.google.gson.JsonObject;
import dev.aicraft.v1.mixin.FlightRocketState;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;

/** A flight budget limits consumption. The stock belongs to the robot and is counted independently. */
final class FlightRockets {
    record Stock(int backpack,int hotbar,int offhand,int shulker,int availableTotal) {}
    record Supply(boolean ready,int restockedFromShulker) {}

    static Stock stock(ServerPlayer actor) {
        var inventory=actor.getInventory();
        int pack=0, hotbar=0;
        for (int slot=0;slot<36;slot++) {
            int count=rocketCount(inventory.getItem(slot));
            pack+=count;
            if (slot<9) hotbar+=count;
        }
        int offhand=rocketCount(actor.getOffhandItem());
        var portable=PortableStorage.of(inventory);
        int shulker=portable==null?0:portable.countIn(actor,PortableStorage.Pocket.SHULKER,FlightRockets::isRocket);
        return new Stock(pack,hotbar,offhand,shulker,pack+offhand+shulker);
    }

    static int readyCount(ServerPlayer actor) {
        int count=rocketCount(actor.getOffhandItem());
        for (int slot=0;slot<9;slot++) count+=rocketCount(actor.getInventory().getItem(slot));
        return count;
    }

    static int budget(ServerPlayer actor,JsonObject args) {
        return args.has("maxRockets")?Tools.integer(args.get("maxRockets"),"maxRockets",0,Integer.MAX_VALUE)
                :stock(actor).availableTotal();
    }

    record PlainRocket(InteractionHand hand,int slot,int longestBoost) {
        boolean fire(ServerPlayer actor) {
            var inventory=actor.getInventory();
            int selected=inventory.getSelectedSlot();
            if (hand==InteractionHand.MAIN_HAND) inventory.setSelectedSlot(slot);
            try { return actor.gameMode.useItem(actor,actor.level(),actor.getItemInHand(hand),hand).consumesAction(); }
            finally { if (hand==InteractionHand.MAIN_HAND) inventory.setSelectedSlot(selected); }
        }
    }

    static PlainRocket shortestPlain(ServerPlayer actor) {
        var best=plain(actor.getOffhandItem(),InteractionHand.OFF_HAND,-1);
        for (int slot=0;slot<9;slot++) {
            var candidate=plain(actor.getInventory().getItem(slot),InteractionHand.MAIN_HAND,slot);
            if (candidate!=null && (best==null || candidate.longestBoost()<best.longestBoost())) best=candidate;
        }
        return best;
    }

    static int attachedTicks(ServerPlayer actor) {
        int remaining=0;
        for (var rocket : actor.level().getEntitiesOfClass(FireworkRocketEntity.class,actor.getBoundingBox().inflate(8),
                entity -> ((FlightRocketState)entity).aicraft$attachedTo()==actor)) {
            var state=(FlightRocketState)rocket;
            remaining=Math.max(remaining,state.aicraft$lifetime()-state.aicraft$life()+1);
        }
        return remaining;
    }

    private static PlainRocket plain(ItemStack stack,InteractionHand hand,int slot) {
        var fireworks=boostSpec(stack);
        return fireworks==null?null:new PlainRocket(hand,slot,10*(1+fireworks.flightDuration())+11);
    }

    private static Fireworks boostSpec(ItemStack stack) {
        if (!stack.is(Items.FIREWORK_ROCKET) || PortableStorage.reserved(stack)) return null;
        var fireworks=stack.get(DataComponents.FIREWORKS);
        return fireworks!=null && fireworks.explosions().isEmpty() && fireworks.flightDuration()>=1
                && fireworks.flightDuration()<=3 && !BoxedItems.named(stack)?fireworks:null;
    }

    static int grade(ItemStack stack){
        var spec=boostSpec(stack);
        return spec==null?0:spec.flightDuration();
    }

    static Map<Integer,Integer> grades(ServerPlayer actor) {
        var counts=new java.util.TreeMap<Integer,Integer>();
        for(int i=0;i<=36;i++){
            var s=i==36?actor.getOffhandItem():actor.getInventory().getItem(i);
            int level=grade(s);
            if(level>0)counts.merge(level,s.getCount(),Integer::sum);
        }
        return counts;
    }

    static String shortfall(Stock stock,int budget,int minimum) {
        if (budget<minimum) return "FLIGHT_ROCKET_BUDGET_SHORT";
        if (stock.availableTotal()<minimum) return "FLIGHT_ROCKET_STOCK_SHORT";
        return null;
    }

    static void report(Map<String,Object> result,ServerPlayer actor,int budget,int remaining) {
        result.put("rocketBudget",budget);
        result.put("rocketBudgetRemaining",remaining);
        result.put("rocketInventory",stock(actor));
        result.put("carriedByFlightDuration",grades(actor));
    }

    static Supply ready(ServerPlayer actor,int remaining) {
        if (readyCount(actor)>0) return new Supply(true,0);
        if (remaining<=0 || actor.isUsingItem() || actor.containerMenu!=actor.inventoryMenu) return new Supply(false,0);
        var inventory=actor.getInventory();
        int packSlot=-1;
        for (int slot=9;slot<36;slot++) {
            var stack=inventory.getItem(slot);
            if (isRocket(stack)) return new Supply(holdAndRestore(actor,slot),0);
            if (packSlot<0 && stack.isEmpty()) packSlot=slot;
        }
        boolean canSwap=false;
        for (int slot=0;slot<9;slot++) {
            var stack=inventory.getItem(slot);
            if (stack.isEmpty()) { packSlot=slot; break; }
            if (!PortableStorage.reserved(stack)) canSwap=true;
        }
        if (packSlot<0 || packSlot>=9 && !canSwap) return new Supply(false,0);
        var portable=PortableStorage.of(inventory);
        var source=portable==null?null:portable.findIn(actor,PortableStorage.Pocket.SHULKER,FlightRockets::isRocket);
        if (source==null) return new Supply(false,0);
        int amount=Math.min(remaining,source.stack().getCount());
        var destination=new PortableStorage.Slot(inventory,packSlot,"pack");
        var receipt=ContainerWork.shift(actor,source,destination,amount,new LinkedHashMap<>());
        if (!receipt.state().equals("verified")) return new Supply(false,0);
        return new Supply(packSlot<9 || holdAndRestore(actor,packSlot),amount);
    }

    private static boolean holdAndRestore(ServerPlayer actor,int packSlot) {
        var inventory=actor.getInventory();
        int selected=inventory.getSelectedSlot();
        boolean ready=HandInventory.hold(actor,packSlot)>=0;
        inventory.setSelectedSlot(selected);
        return ready;
    }

    private static int rocketCount(ItemStack stack) { return isRocket(stack)?stack.getCount():0; }
    private static boolean isRocket(ItemStack stack) { return boostSpec(stack)!=null; }
}
