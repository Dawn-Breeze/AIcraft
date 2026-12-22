package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.*;
import net.minecraft.world.phys.BlockHitResult;
import static dev.aicraft.v1.Warehouse.*;

/** Player demonstration. A logical lane is a whole physical container, never a clicked half. */
final class StationTrace {
    final ServerPlayer owner;
    final Map<BlockPos,Integer> inputs=new LinkedHashMap<>();
    private final List<String> start=new ArrayList<>(),stop=new ArrayList<>();
    private AbstractContainerMenu opened,bench;
    private String product="",preview="";
    void crafted(AbstractContainerMenu menu,net.minecraft.world.item.ItemStack stack){
        if(menu!=bench||!stop.isEmpty())return;
        String key=stack.isEmpty()?preview:WorldAccess.item(stack);
        if(key.isBlank())return;
        if(!product.isEmpty()&&!product.equals(key)){fail("一次示范请只合成一种产物");return;}
        if(product.isEmpty())trace("crafted",Map.of("item",key));
        product=key;
    }
    private BlockPos lane,table,box,output;
    private int baseline,last=-1,packed,taken;
    private final Map<String,String> fields=new LinkedHashMap<>();
    private String problem="";
    private boolean packing;
    StationTrace(ServerPlayer owner){this.owner=owner;}
    private void trace(String event,Object details){
        AICraft.instance.localPartner(owner).console().machines().trace("station."+event,details);
    }
    String hint(){
        if(!problem.isBlank())return problem;
        if(inputs.size()<9)return "标准满盒投料 "+inputs.size()+"/9 · 每路等量";
        if(start.isEmpty())return "请演示开机";
        if(table==null||product.isEmpty())return "请打开工作台并实际合成一次";
        if(stop.isEmpty())return "合成结束后关闭工作台并演示关机";
        if(box!=null&&packed<=0)return "请向目标潜影盒装入产物";
        if(output==null)return "打开装盒位并装货，机器自动装盒可直接从出口取成品满盒";
        return "已识别成品出口 · T+C 复核";
    }
    private void fail(String reason){if(problem.isEmpty())problem=reason;}
    private String pose(){
        var v=owner.position();
        return "pose "+v.x+" "+v.y+" "+v.z+" "+owner.getYRot()+" "+owner.getXRot()+" "+owner.isShiftKeyDown();
    }
    void action(String raw){
        if(inputs.size()!=9||box!=null||output!=null){fail("请依次投满九路、开机、打开工作台、关机、装盒、取出成品");return;}
        var list=table==null?start:stop;
        int now=owner.level().getServer().getTickCount();
        String line=raw.startsWith("command ")?raw:pose()+" | "+raw;
        if(last==now&&!list.isEmpty()&&list.getLast().equals(line))return;
        if(!list.isEmpty()&&now-last>=10)list.add("wait "+(now-last));
        if(list.size()>=24||line.length()>480){fail("合成站开关流程过长");return;}
        list.add(line);last=now;
        trace("control",Map.of("phase",table==null?"on":"off","kind",raw.split(" ",2)[0],"steps",list.size()));
    }
    private void location(String key,BlockHitResult hit){
        fields.put(key,xyz(hit.getBlockPos()));
        fields.put(key+"Pose",pose());
        var v=hit.getLocation();fields.put(key+"Hit",v.x+" "+v.y+" "+v.z);
        fields.put(key.equals("table")?"stand":"packStand",xyz(owner.blockPosition()));
        trace(key,Map.of("target",xyz(hit.getBlockPos()),"pose",pose(),"hit",fields.get(key+"Hit")));
    }
    void open(BlockHitResult hit){
        opened=null;
        var p=hit.getBlockPos();
        var w=owner.level();
        if(owner.containerMenu==owner.inventoryMenu)return;
        var state=w.getBlockState(p);
        if(state.is(Blocks.CRAFTING_TABLE)){
            if(inputs.size()!=9||start.isEmpty()||!stop.isEmpty())fail("请完成九路投料并开机后再打开工作台");
            if(table!=null&&!table.equals(p))fail("示范时请只使用一个工作台");
            bench=owner.containerMenu;table=p.immutable();location("table",hit);return;
        }
        if(!(w.getBlockEntity(p) instanceof net.minecraft.world.Container))return;
        packing=table!=null&&state.getBlock() instanceof ShulkerBoxBlock;
        if(packing){
            if(stop.isEmpty())fail("请先演示关机，再装盒");
            if(box!=null&&!box.equals(p))fail("演示中出现多个装盒位置");
            box=p.immutable();location("box",hit);
        }
        lane=Collections.min(SupplyScope.parts(w,p)).immutable();opened=owner.containerMenu;
    }
    void click(AbstractContainerMenu menu,boolean after){
        if(menu==bench){
            if(!after)preview=menu.getSlot(0).hasItem()?WorldAccess.item(menu.getSlot(0).getItem()):"";
            return;
        }
        if(menu!=opened)return;
        int count=0;
        for(var slot:menu.slots){
            if(slot.container==owner.getInventory()||!slot.hasItem())continue;
            var stack=slot.getItem();
            if(packing?WorldAccess.item(stack).equals(product):
                    table==null?BoxedItems.standard(stack):!product.isEmpty()&&AssemblyStation.full(stack,product))count+=stack.getCount();
        }
        if(!after){baseline=count;return;}
        int delta=count-baseline;
        if(delta==0)return;
        if(table==null){
            if(!start.isEmpty()){fail("开机后不能再修改示范投料");return;}
            if(!inputs.containsKey(lane)&&inputs.size()>=9){fail("投料超过九路");return;}
            inputs.merge(lane,delta,Integer::sum);
        }else if(packing)packed+=delta;
        else if(delta<0||output!=null){
            if(stop.isEmpty()||inputs.containsKey(lane)||output!=null&&!output.equals(lane)){fail("请关机后从同一个独立出口取出成品满盒");return;}
            output=lane;taken-=delta;
        }
        trace("transfer",Map.of("container",xyz(lane),"delta",delta,"inputs",inputs.size(),"packed",packed,"taken",taken));
    }
    Map<String,String> finish(){
        fields.put("onDemo",String.join("\n",start));fields.put("offDemo",String.join("\n",stop));
        fields.put("packing",box==null?"机器自动":"机器人装盒");
        fields.put("laneOrder",String.join(";",inputs.keySet().stream().map(Warehouse::xyz).toList()));
        if(!inputs.isEmpty()){
            var parts=inputs.keySet().stream().flatMap(p->SupplyScope.parts(owner.level(),p).stream()).toList();
            fields.put("a",xyz(parts.stream().reduce(BlockPos::min).orElseThrow()));
            fields.put("b",xyz(parts.stream().reduce(BlockPos::max).orElseThrow()));
        }
        if(output!=null){
            var parts=SupplyScope.parts(owner.level(),output);
            fields.put("outputA",xyz(Collections.min(parts)));fields.put("outputB",xyz(Collections.max(parts)));
        }
        if(inputs.size()!=9||new HashSet<>(inputs.values()).size()!=1||inputs.values().iterator().next()<=0)
            fail("九路需各投入等量标准满盒，已识别 "+inputs.size()+"/9 路");
        if(start.isEmpty()||stop.isEmpty())fail("请在打开工作台前演示开机，关闭工作台后演示关机");
        if(table==null||product.isBlank())fail("尚未记录到工作台合成取出产物");
        if(box!=null&&packed<=0)fail("没有记录到产物装入目标潜影盒");
        if(output==null||taken<=0)fail("没有记录到从出口取出成品满盒");
        try{
            if(problem.isEmpty()){
                var cfg=AICraft.JSON.fromJson(AICraft.JSON.toJsonTree(fields),AssemblyStation.Config.class);
                cfg.validate(owner.level());
                MachineRuntime.script(fields.get("onDemo"));MachineRuntime.script(fields.get("offDemo"));
            }
        }catch(RuntimeException ex){fail(String.valueOf(ex.getMessage()));}
        fields.put("demoError",problem);
        trace("finish",Map.of("order",fields.get("laneOrder"),"inputs",inputs.values(),"on",start.size(),"off",stop.size(),
                "packed",packed,"taken",taken,"output",fields.getOrDefault("outputA",""),"error",problem));
        return Map.copyOf(fields);
    }
}
