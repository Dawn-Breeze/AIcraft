package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.phys.AABB;

/** A port is the only endpoint we touch. Upstream inventory is evidence for waiting, never a withdrawal slot. */
final class ProjectStock {
    record Port(String type,String dimension,int x,int y,int z,int waitTicks,int keep,String machine) {
        BlockPos pos(){return new BlockPos(x,y,z);}
        boolean bulk(){return type.equals("bulk");}
        boolean site(){return type.equals("site");}
        boolean furnace(){return type.equals("furnace");}
        String label(){return type+" "+pos().toShortString()+(machine.isBlank()?"":" "+machine);}
    }
    record Count(int loose,int full,int partial){
        int units(int size){return loose+partial+full*27*size;}
        Count add(Count b){return new Count(loose+b.loose,full+b.full,partial+b.partial);}
    }
    static final Count EMPTY=new Count(0,0,0);
    record Flow(Count now,int upstream,int available,boolean partial){}
    static boolean same(ItemStack a,ItemStack b){
        return !a.isEmpty()&&!b.isEmpty()&&!PortableStorage.reserved(a)&&ItemStack.isSameItemSameComponents(a,b);
    }
    static int limit(Container c){return c instanceof net.minecraft.world.entity.player.Inventory?36:c.getContainerSize();}
    static int boxed(ItemStack box,ItemStack item){
        if(box.getCount()!=1||BoxedItems.named(box)||PortableStorage.reserved(box)||!(box.getItem() instanceof BlockItem b)||!(b.getBlock() instanceof ShulkerBoxBlock))return 0;
        var payload=box.get(DataComponents.CONTAINER);
        if(payload==null)return 0;
        int count=0;
        for(var s:payload.nonEmptyItemCopyStream().toList()){
            if(!same(s,item))return 0;
            count+=s.getCount();
        }
        return count;
    }
    static Count count(Container c,ItemStack item){
        if(c==null)return EMPTY;
        int loose=0,full=0,partial=0;
        for(int i=0;i<limit(c);i++){
            var s=c.getItem(i);
            if(same(s,item))loose+=s.getCount();
            else{
                int n=boxed(s,item);
                if(n==27*item.getMaxStackSize()&&BoxedItems.standard(s))full++;
                else partial+=n;
            }
        }
        return new Count(loose,full,partial);
    }
    static Container at(ServerLevel world,BlockPos p){
        if(world==null||WorldAccess.state(world,p)==null||!MachineAccess.permitted(world,p,"read"))return null;
        var be=world.getBlockEntity(p);
        if(be instanceof RandomizableContainerBlockEntity r&&r.getLootTable()!=null)return null;
        if(be instanceof ChestBlockEntity)return ContainerWork.storage(world,p).container();
        if(be instanceof BarrelBlockEntity barrel){
            var q=Warehouse.partner(world,p);
            if(q!=null){
                var other=world.getBlockEntity(q);
                return Warehouse.safe(other)&&Warehouse.safe(barrel)?new net.minecraft.world.CompoundContainer(barrel,(Container)other):null;
            }
            return barrel;
        }
        if(be instanceof ShulkerBoxBlockEntity||be instanceof AbstractFurnaceBlockEntity)
            return (Container)be;
        return null;
    }
    static boolean close(ServerPlayer actor,BlockPos p){
        return MachineAccess.close(actor,p);
    }
    // A production output can fill compatible partial piles. A box lane needs
    // a physically empty slot; a partly filled box is not a free slot.
    static int outputRoom(Container c,ItemStack item,boolean bulk){
        int n=0;
        for(int i=0;i<limit(c);i++){
            var s=c.getItem(i);
            if(bulk){
                if(s.isEmpty()&&c.canPlaceItem(i,Items.SHULKER_BOX.getDefaultInstance()))n+=27*item.getMaxStackSize();
            }else if((s.isEmpty()||same(s,item))&&c.canPlaceItem(i,item)){
                n+=Math.max(0,Math.min(item.getMaxStackSize(),c.getMaxStackSize(item))-s.getCount());
            }
        }
        return n;
    }
    static int spaceSlot(Container c,ItemStack stack){
        int empty=-1;
        for(int i=0;i<limit(c);i++){
            var s=c.getItem(i);
            if(!c.canPlaceItem(i,stack))continue;
            if(s.isEmpty()&&empty<0)empty=i;
            if(same(s,stack)&&s.getCount()<Math.min(s.getMaxStackSize(),c.getMaxStackSize(stack)))return i;
        }
        return empty;
    }
    static boolean refill(Container pack,int slot,Container dest,ItemStack item){
        if(!dest.isEmpty()||dest.getContainerSize()<27)return false;
        var box=pack.getItem(slot);
        if(!BoxedItems.standard(box)||boxed(box,item)!=27*item.getMaxStackSize())return false;
        for(int i=0;i<27;i++)if(!dest.canPlaceItem(i,item)||dest.getMaxStackSize(item)<item.getMaxStackSize())return false;
        var saved=box.copy();
        var empty=box.copy();empty.set(DataComponents.CONTAINER,ItemContainerContents.EMPTY);
        pack.setItem(slot,empty);
        try{
            for(int j=0;j<27;j++)dest.setItem(j,item.copyWithCount(item.getMaxStackSize()));
            if(loose(dest,item)!=27*item.getMaxStackSize())throw new IllegalStateException("散货箱写入未确认");
        }catch(RuntimeException ex){
            for(int j=0;j<27;j++)dest.setItem(j,ItemStack.EMPTY);
            pack.setItem(slot,saved);throw ex;
        }
        pack.setChanged();dest.setChanged();return true;
    }
    static int move(Container src,int from,Container dst,int to,int max){
        if(src==dst||from<0||to<0||max<=0)return 0;
        var s=src.getItem(from);var d=dst.getItem(to);
        if(s.isEmpty()||PortableStorage.reserved(s)||!dst.canPlaceItem(to,s)||!d.isEmpty()&&!same(d,s))return 0;
        int n=Math.min(Math.min(max,s.getCount()),Math.min(dst.getMaxStackSize(s),s.getMaxStackSize())-d.getCount());
        if(n<=0)return 0;
        int expected=n+d.getCount();
        var moved=s.copyWithCount(expected);
        int before=s.getCount();
        var original=s.copy();
        var removed=src.removeItem(from,n);
        var after=src.getItem(from);
        if(!same(removed,original)||removed.getCount()!=n||after.getCount()!=before-n||!after.isEmpty()&&!same(after,original))
            throw new IllegalStateException("来源扣减未确认，请核对两个容器");
        dst.setItem(to,moved);
        src.setChanged();dst.setChanged();
        var received=dst.getItem(to);
        if(!same(received,original)||received.getCount()!=expected)
            throw new IllegalStateException("目的槽写入未确认，请核对两个容器");
        return n;
    }
    static int loose(Container c,ItemStack item){
        int total=0;
        for(int i=0;i<limit(c);i++)if(same(c.getItem(i),item))total+=c.getItem(i).getCount();
        return total;
    }
    // Only pack real, empty, unbound boxes. Components of the box and of all contents are preserved.
    static boolean repack(Container c,ItemStack item){return repack(c,item,s->true);}
    static boolean repack(Container c,ItemStack item,java.util.function.Predicate<ItemStack> spare){
        if(!item.getItem().canFitInsideContainerItems())return false;
        int size=item.getMaxStackSize();
        if(size==1||loose(c,item)<27*size)return false;
        for(int i=0;i<limit(c);i++){
            var box=c.getItem(i);
            if(BoxedItems.named(box)||PortableStorage.reserved(box)||!(box.getItem() instanceof BlockItem b)
                    ||!(b.getBlock() instanceof ShulkerBoxBlock)||box.getCount()!=1)continue;
            var old=box.get(DataComponents.CONTAINER);
            if(old!=null&&old.nonEmptyItemCopyStream().findAny().isPresent()||!spare.test(box))continue;
            int need=size*27;
            var slots=NonNullList.withSize(27,ItemStack.EMPTY);
            for(int j=0;j<27;j++)slots.set(j,item.copyWithCount(size));
            for(int j=0;j<limit(c)&&need>0;j++)if(same(c.getItem(j),item)){
                int n=Math.min(need,c.getItem(j).getCount());
                c.removeItem(j,n);need-=n;
            }
            box.set(DataComponents.CONTAINER,ItemContainerContents.fromItems(slots));
            c.setChanged();return true;
        }
        return false;
    }
    static int find(Container c,ItemStack item){
        for(int i=0;i<limit(c);i++)if(same(c.getItem(i),item))return i;
        return -1;
    }
    static int moveItem(Container src,Container dst,ItemStack item,int max,boolean whole,boolean onlyFull){
        return moveItem(src,dst,item,max,whole,onlyFull,s->true);
    }
    static int moveItem(Container src,Container dst,ItemStack item,int max,boolean whole,boolean onlyFull,
                        java.util.function.Predicate<ItemStack> allowed){
        int capacity=item.getMaxStackSize()*27;
        if(whole){
            for(int i=0;i<limit(src);i++){
                var s=src.getItem(i);
                int n=boxed(s,item);
                if(n>0&&n<=max&&allowed.test(s)&&(!onlyFull||n==capacity&&BoxedItems.standard(s))&&move(src,i,dst,spaceSlot(dst,s),1)==1)return n;
            }
        }
        return onlyFull||!allowed.test(item)?0:move(src,find(src,item),dst,spaceSlot(dst,item),max);
    }
    // Split only boxes already withdrawn to the robot. Never return a partial box to a bulk port.
    static boolean unpack(Container pack,ItemStack item){
        for(int i=0;i<limit(pack);i++){
            var box=pack.getItem(i);
            if(boxed(box,item)==0)continue;
            var slots=NonNullList.withSize(27,ItemStack.EMPTY);
            box.get(DataComponents.CONTAINER).copyInto(slots);
            int target=spaceSlot(pack,item);
            if(target<0)return false;
            for(var row:slots)if(!row.isEmpty()){
                var old=pack.getItem(target);
                int n=Math.min(row.getCount(),item.getMaxStackSize()-old.getCount());
                row.shrink(n);
                box.set(DataComponents.CONTAINER,ItemContainerContents.fromItems(slots));
                pack.setItem(target,item.copyWithCount(old.getCount()+n));
                pack.setChanged();return true;
            }
        }
        return false;
    }
    static Flow flow(ServerLevel world,Port port,ItemStack item,int floor,boolean trace){
        return flow(world,port,item,floor,trace,at(world,port.pos()));
    }
    static Flow flow(ServerLevel world,Port port,ItemStack item,int floor,boolean trace,Container source){
        if(source==null)return new Flow(EMPTY,0,0,true);
        var now=count(source,item);
        int size=item.getMaxStackSize(),cap=size*27;
        int visible=port.bulk()?now.full()*cap:port.type().equals("loose")?now.loose():now.units(size);
        int upstream=0;
        boolean uncertain=false;
        var seen=new HashSet<BlockPos>();var q=new ArrayDeque<BlockPos>();
        q.add(port.pos());seen.add(port.pos());
        var storage=ContainerWork.storage(world,port.pos());
        if(storage.error()==null)for(var p:storage.blocks())if(seen.add(p))q.add(p);
        while(trace&&!q.isEmpty()&&seen.size()<256){
            var dest=q.remove();
            for(Direction d:Direction.values()){
                var p=dest.relative(d);
                if(seen.contains(p))continue;
                var state=WorldAccess.state(world,p);
                if(state==null){uncertain=true;continue;}
                boolean into=state.is(Blocks.HOPPER)&&state.getValue(HopperBlock.FACING)==d.getOpposite()
                        ||state.is(Blocks.DROPPER)&&state.getValue(DispenserBlock.FACING)==d.getOpposite();
                boolean pulled=d==Direction.UP&&world.getBlockState(dest).is(Blocks.HOPPER)
                        && (state.getBlock() instanceof ChestBlock||state.is(Blocks.BARREL)||state.getBlock() instanceof ShulkerBoxBlock);
                if(!into&&!pulled)continue;
                if(!MachineAccess.permitted(world,p,"read")){uncertain=true;continue;}
                var below=WorldAccess.state(world,p.below());
                if(below==null||below.is(Blocks.HOPPER)&&!p.below().equals(dest)){uncertain=true;continue;}
                if(!(world.getBlockEntity(p) instanceof Container c)
                        ||c instanceof RandomizableContainerBlockEntity r&&r.getLootTable()!=null)continue;
                // Filter hoppers and mixed transport components can contain permanent fillers.
                boolean mixed=false;
                for(int i=0;i<c.getContainerSize();i++){
                    var stack=c.getItem(i);
                    if(!stack.isEmpty()&&!same(stack,item)&&boxed(stack,item)==0){mixed=true;break;}
                }
                if(mixed){uncertain=true;continue;}
                if(state.getBlock() instanceof ChestBlock&&state.getValue(ChestBlock.TYPE)!=net.minecraft.world.level.block.state.properties.ChestType.SINGLE){
                    var second=p.relative(ChestBlock.getConnectedDirection(state));
                    var branch=WorldAccess.state(world,second.below());
                    if(branch==null||branch.is(Blocks.HOPPER)){uncertain=true;continue;}
                    if(world.getBlockEntity(second) instanceof Container other&&seen.add(second)){
                        var otherCount=count(other,item);
                        upstream+=port.bulk()?otherCount.full()*cap:otherCount.units(size);
                        q.add(second);
                    }
                }
                var n=count(c,item);
                upstream+=port.bulk()?n.full()*cap:n.units(size);
                seen.add(p);q.add(p);
            }
        }
        // A confirmed minimum is enforced against physically accessible inventory only.
        int locked=Math.max(floor,port.keep()*(port.bulk()?cap:1));
        return new Flow(now,upstream,Math.max(0,visible-locked),uncertain||!q.isEmpty());
    }
}
