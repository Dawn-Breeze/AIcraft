package dev.aicraft.v1;

import java.util.*;
import com.google.gson.*;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import static dev.aicraft.v1.ProjectStock.*;

/** In-memory checks only. Does not start a world, load a player or call a model. */
public final class StockChecks {
    private static int checked;
    private static void expect(boolean result,String label){
        if(!result)throw new AssertionError(label);
        checked++;
    }
    public static void main(String[] args){
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries=net.minecraft.data.registries.VanillaRegistries.createWorldLookup();
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(e->e.apply());
        var rock=new ItemStack(Items.COBBLESTONE);
        var snow=new ItemStack(Items.SNOWBALL);
        var chest=new SimpleContainer(27);
        for(int i=0;i<26;i++)chest.setItem(i,snow.copyWithCount(16));
        chest.setItem(26,rock.copyWithCount(41));
        expect(outputRoom(chest,rock,false)==23,"production headroom");
        expect(outputRoom(chest,rock,true)==0,"no free box slot");
        var image=new ArrayList<ItemStack>();
        for(int i=0;i<27;i++)image.add(chest.getItem(i));
        expect(ProjectManifest.reserve(image,rock,384)==23,"partial stack");
        expect(chest.getItem(26).getCount()==41,"simulation must not mutate real slots");
        expect(ProjectManifest.reserve(image,snow,1)==0,"full destination");
        image.set(0,ItemStack.EMPTY);
        expect(ProjectManifest.reserve(image,snow,20)==16,"stack size 16");
        expect(ProjectManifest.reserve(image,rock,1)==0,"two lines cannot share a free slot");
        var pack=new SimpleContainer(36);
        pack.setItem(1,rock.copyWithCount(64));
        expect(moveItem(pack,chest,rock,384,false,false)==23,"actual transfer");
        expect(loose(pack,rock)==41&&loose(chest,rock)==64,"conservation");
        expect(moveItem(pack,chest,rock,384,false,false)==0,"replay yields no transfer");
        for(var item:List.of(snow,rock)){
            int max=item.getMaxStackSize(),units=max*27;
            var source=new SimpleContainer(28);
            for(int i=0;i<27;i++)source.setItem(i,item.copyWithCount(max));
            var box=new ItemStack(Items.SHULKER_BOX);
            box.set(DataComponents.CUSTOM_NAME,Component.literal("reserved"));
            source.setItem(27,box);
            expect(!repack(source,item),"named box protected");
            source.setItem(27,new ItemStack(Items.SHULKER_BOX));
            expect(!repack(source,item,s->false),"ordered empty box retained");
            expect(repack(source,item)&&count(source,item).full()==1,"bulk packing");
            var staging=new SimpleContainer(1);
            staging.setItem(0,source.getItem(27).copy());
            var looseBin=new SimpleContainer(27);
            looseBin.setItem(16,new ItemStack(Items.STICK));
            expect(!refill(staging,0,looseBin,item),"non-empty manual lane");
            looseBin.clearContent();
            expect(!refill(staging,0,looseBin,new ItemStack(Items.DIRT)),"wrong classification");
            expect(refill(staging,0,looseBin,item)&&loose(looseBin,item)==units&&BoxedItems.empty(staging.getItem(0)),"refill entire box");
            expect(moveItem(source,pack,item,units-1,true,true)==0,"bulk requires whole box");
            expect(moveItem(source,pack,item,units,true,true,s->false)==0,"port rule");
            int before=count(pack,item).units(max);
            expect(moveItem(source,pack,item,units,true,true)==units,"bulk move");
            expect(unpack(pack,item)&&count(pack,item).units(max)==before+units,"preserve remainder");
        }
        var state=new TransferWork.State(new TransferWork.Spec(List.of(0,0,0),List.of(2,0,0),"a","a","item",null,false),384,"s","j");
        state.delivered=23;state.writes=2;
        expect(state.canRelease("TRANSFER_DESTINATION_FULL"),"auxiliary blocked");
        expect(!state.canRelease("TRANSFER_STORAGE_CHANGED"),"changed identity");
        var work=new TransferWork(null,null,state,"s",s->{});
        expect(((Map<?,?>)work.progress()).get("deliveredDelta").equals(0),"no double counting on resume");
        state.requestedDestination=List.of(3,0,0);
        expect(!state.canRelease("TRANSFER_BACKPACK_FULL"),"pending redirect");
        var direct=new TransferWork.State(new TransferWork.Spec(List.of(0,0,0),List.of(2,0,0),"a","a","item",null,true),384,"s","j");
        expect(!direct.canRelease("TRANSFER_DESTINATION_FULL"),"retain explicit obligation");
        var row=new JsonObject();var items=new JsonObject();row.add("collected",items);
        expect(!TaskActivity.positive(row,"collected"),"empty collection");
        items.addProperty("minecraft:stone",2);
        expect(TaskActivity.positive(row,"collected"),"positive collection");
        var grouped=TaskPlan.decision("{stages:[{name:'phase',steps:[{tool:'body.status',args:{}}]}]}");
        expect(grouped.has("goals")&&!grouped.has("tool"),"grouped steps retain scheduling");
        var one=TaskPlan.decision("{stages:[{tool:'body.status'}]}");
        expect(one.has("args")&&!one.has("then"),"one action");
        var paused=JsonParser.parseString("{state:'paused',pauseCode:'MODEL_BLOCKED'}").getAsJsonObject();
        expect(GoalLedger.resumesOnSupplement(paused),"model pause accepts a revision");
        for(String gate:List.of("action","manualPause","uncertainWrite","queuePaused","transfer","cancelRequested")){
            paused.addProperty(gate,true);
            expect(!GoalLedger.resumesOnSupplement(paused),"supplement preserves "+gate);
            paused.remove(gate);
        }
        paused.addProperty("pauseCode","THREAT_PERSISTS");
        expect(!GoalLedger.resumesOnSupplement(paused),"safety pause");
        expect(MachineFeed.ordinaryRefill("补充机器耗材")&&!MachineFeed.ordinaryRefill("补充十二个")
                &&!MachineFeed.ordinaryRefill("补至最低库存"),"target versus explicit quantity");
        var emptyOrder=FetchOrder.parse("取12个空盒",s->s,s->s,s->1,new ArrayDeque<>(),"minecraft:overworld");
        expect(emptyOrder!=null&&emptyOrder.get("item").getAsString().equals("minecraft:shulker_box")
                &&emptyOrder.get("amount").getAsInt()==12,"empty boxes are pieces");
        var batch=MachineDeposit.order(JsonParser.parseString("{items:{stone:2,stick:3}}").getAsJsonObject());
        expect(batch.equals(Map.of("minecraft:stone",2,"minecraft:stick",3)),"batch normalization");
        var demo=new AssemblyStation.Config();
        demo.laneOrder="2 0 0;0 0 0;1 0 0;3 0 0;4 0 0;5 0 0;6 0 0;7 0 0;8 0 0";
        demo.laneEnds=new ArrayList<>(List.of(demo.laneOrder.split(";")));demo.laneEnds.set(0,"2 0 1");
        var saved=new Gson().fromJson(new Gson().toJson(demo),AssemblyStation.Config.class);
        var lanes=saved.inputZones("minecraft:overworld");
        expect(lanes.size()==9&&lanes.get(0).a.equals("2 0 0")&&lanes.get(0).b.equals("2 0 1")
                &&lanes.get(1).a.equals("0 0 0"),"ordered lanes preserve the two halves of a double chest");
        expect(AssemblyStation.Config.pose("pose 2.5 1.0 -0.5 90.0 30.0 false","2 1 -1").yaw()==90f,"recorded view");
        var evidence=JsonParser.parseString("{evidence:'a,b'}").getAsJsonObject();
        expect(Partner.completionJobs(evidence).equals(List.of("a","b")),"multiple receipts");
        var old=new Gson().fromJson("{}",ProjectDesk.Checkpoint.class);
        expect(old.shortfall.isEmpty()&&old.shipped.isEmpty(),"old checkpoint defaults");
        System.out.println("Passed "+checked+" offline checks");
    }
}
