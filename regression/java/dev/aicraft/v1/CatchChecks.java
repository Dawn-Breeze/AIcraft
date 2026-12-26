package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class CatchChecks {
    public static void main(String[] args) {
        checkingOpeningStock();
        checkingConsumedStock();
        checkingNegativeNetChange();
        checkingUnrelatedItems();
        checkingMealRecord();
    }

    private static void checkingOpeningStock() {
        var initial=Map.of("minecraft:cod",3,"minecraft:dirt",64);
        var current=Map.of("minecraft:cod",5,"minecraft:dirt",64);
        var settled=FishingTrip.compareInventory(initial,current,Set.of("minecraft:cod"));
        equal(settled.netChange(),Map.of("minecraft:cod",2),"opening stock netChange");
        equal(settled.available(),Map.of("minecraft:cod",5),"opening stock available");
    }

    private static void checkingConsumedStock() {
        var initial=Map.of("minecraft:salmon",2);
        var current=Map.<String,Integer>of();
        var settled=FishingTrip.compareInventory(initial,current,Set.of("minecraft:salmon"));
        equal(settled.netChange(),Map.of("minecraft:salmon",-2),"consumed stock netChange");
        equal(settled.available(),Map.of("minecraft:salmon",0),"consumed stock available includes zero");
    }

    private static void checkingNegativeNetChange() {
        var initial=Map.of("minecraft:tropical_fish",5);
        var current=Map.of("minecraft:tropical_fish",1);
        var settled=FishingTrip.compareInventory(initial,current,Set.of("minecraft:tropical_fish"));
        equal(settled.netChange(),Map.of("minecraft:tropical_fish",-4),"negative netChange");
        equal(settled.available(),Map.of("minecraft:tropical_fish",1),"negative netChange available");
    }

    private static void checkingUnrelatedItems() {
        var initial=Map.of("minecraft:cod",1,"minecraft:bread",10);
        var current=Map.of("minecraft:cod",3,"minecraft:bread",2,"minecraft:oak_planks",12);
        var settled=FishingTrip.compareInventory(initial,current,Set.of("minecraft:cod"));
        equal(settled.netChange(),Map.of("minecraft:cod",2),"unrelated items excluded from netChange");
        equal(settled.available(),Map.of("minecraft:cod",3),"unrelated items excluded from available");
    }

    private static void checkingMealRecord() {
        int used=LocalSurvival.mealUseCount(4,7);
        check(used==3,"meal uses difference");
        var actorState=new LinkedHashMap<String,Object>();
        actorState.put("food",12);
        var event=LocalSurvival.gearAte("minecraft:bread",used,actorState);
        equal(event.get("item"),"minecraft:bread","meal item");
        equal(event.get("count"),3,"meal count");
        equal(event.get("food"),12,"meal state preserved");
    }

    private static void check(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }

    private static void equal(Object actual,Object expected,String message) {
        if(!expected.equals(actual))throw new AssertionError(message+": expected "+expected+" but got "+actual);
    }
}
