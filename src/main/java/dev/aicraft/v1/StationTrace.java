package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.*;

/** Learn locations and order from a full-grid run. Recipe contents are always supplied by the recipe manager. */
final class StationTrace {
    final ServerPlayer owner;
    final Map<BlockPos,Integer> inputs=new LinkedHashMap<>();
    private AbstractContainerMenu opened;
    private BlockPos lane,table,stand,box,packer;
    private int baseline;
    StationTrace(ServerPlayer owner){this.owner=owner;}
    void open(BlockPos p){
        opened=null;
        var actor=owner;
        if(actor.containerMenu==actor.inventoryMenu)return;
        var state=actor.level().getBlockState(p);
        if(state.is(Blocks.CRAFTING_TABLE)){
            table=p.immutable();stand=actor.blockPosition().immutable();return;
        }
        if(table!=null&&state.getBlock() instanceof ShulkerBoxBlock){
            box=p.immutable();packer=actor.blockPosition().immutable();return;
        }
        if(table==null&&actor.level().getBlockEntity(p) instanceof net.minecraft.world.Container){
            lane=p.immutable();opened=actor.containerMenu;
        }
    }
    void click(AbstractContainerMenu menu,boolean after){
        if(menu!=opened)return;
        int count=0;
        for(var slot:menu.slots)if(slot.container!=owner.getInventory()&&BoxedItems.standard(slot.getItem()))count+=slot.getItem().getCount();
        if(!after)baseline=count;
        else if(count!=baseline)inputs.merge(lane,count-baseline,Integer::sum);
    }
    Map<String,String> finish(){
        if(inputs.size()!=9||new HashSet<>(inputs.values()).size()!=1||inputs.values().iterator().next()<=0)
            throw new IllegalArgumentException("请按配方顺序给九个容器各存入等量标准满盒，使用九格都有原料的示范配方");
        if(table==null)throw new IllegalArgumentException("尚未记录工作台和站位");
        var order=new ArrayList<>(inputs.keySet());
        var min=order.getFirst();var max=min;
        for(var p:order){min=BlockPos.min(min,p);max=BlockPos.max(max,p);}
        var cfg=new AssemblyStation.Config();
        cfg.a=Warehouse.xyz(min);cfg.b=Warehouse.xyz(max);
        cfg.stand=Warehouse.xyz(stand);cfg.table=Warehouse.xyz(table);
        cfg.packing=box==null?"机器自动":"机器人装盒";
        if(box!=null){cfg.box=Warehouse.xyz(box);cfg.packStand=Warehouse.xyz(packer);}
        for(var axis:Direction.Axis.values())for(String dir:List.of("正序","逆序")){
            cfg.axis=axis.name();cfg.direction=dir;
            if(order.stream().map(p->p.get(axis)).distinct().count()!=9)continue;
            var bins=cfg.lanes(owner.level());
            boolean same=true;
            for(int i=0;i<9;i++)if(!SupplyScope.parts(owner.level(),bins.get(i).p()).contains(order.get(i)))same=false;
            if(!same)continue;
            cfg.validate(owner.level());
            return Map.of("a",cfg.a,"b",cfg.b,"axis",cfg.axis,"direction",cfg.direction,"stand",cfg.stand,
                    "table",cfg.table,"packing",cfg.packing,"packStand",cfg.packStand,"box",cfg.box);
        }
        throw new IllegalArgumentException("无法确定九路输入的排序轴，请检查双容器边界与投料顺序");
    }
}
