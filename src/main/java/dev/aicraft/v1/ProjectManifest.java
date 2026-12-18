package dev.aicraft.v1;

import java.util.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import static dev.aicraft.v1.ProjectStock.*;

/** Per-trip destination images. Estimates reserve space only, receipts come from live slots. */
final class ProjectManifest {
    private final ProjectSupply job;
    private final ProjectDesk desk;
    private final Map<Port,Image> images=new LinkedHashMap<>();
    private final Set<String> visited=new HashSet<>();
    private final Map<net.minecraft.world.item.Item,List<String>> byItem=new HashMap<>();
    private final Map<Port,Map<String,Integer>> lines=new HashMap<>();
    private final Map<String,Integer> totals=new HashMap<>();
    private int index;
    private boolean ready;
    private boolean verified;
    void resurvey(){ready=false;verified=false;index=0;}
    private record Image(String identity,List<ItemStack> slots,boolean shulker){}
    ProjectManifest(ProjectSupply job){
        this.job=job;desk=job.desk;
        for(String key:job.keys)byItem.computeIfAbsent(desk.plan.materials.get(key).getItem(),unused->new ArrayList<>()).add(key);
    }

    private Image read(Port p,Container c){
        var level=job.level(p);
        var slots=new ArrayList<ItemStack>();
        for(int i=0;i<c.getContainerSize();i++)slots.add(c.getItem(i).copy());
        return new Image(readIdentity(p),slots,level.getBlockEntity(p.pos()) instanceof net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity);
    }
    private boolean inspect(Port p,Container c){
        var w=job.level(p);
        if(c==null||w.getBlockState(p.pos()).getBlock() instanceof AbstractFurnaceBlock||
                !MachineAccess.permitted(w,p.pos(),"put")){
            job.stalled="交付箱不可用或未开放存入 · "+p.label();return false;
        }
        var snapshot=read(p,c);
        var old=images.get(p);
        if(old!=null&&!old.identity.equals(snapshot.identity)){
            job.stalled="交付箱结构发生变化 · "+p.label();return false;
        }
        if(old!=null||images.values().stream().noneMatch(i->i.identity.equals(snapshot.identity))){
            images.put(p,snapshot);
            var counts=new HashMap<String,Integer>();
            for(var stack:snapshot.slots)record(counts,stack);
            var previous=lines.put(p,counts);
            if(previous!=null)previous.forEach((k,n)->totals.merge(k,-n,Integer::sum));
            counts.forEach((k,n)->totals.merge(k,n,Integer::sum));
        }
        return true;
    }
    // Visit unloaded sites without retaining a live block entity or forcing chunks.
    boolean survey(boolean finalCheck){
        if(job.sites.isEmpty()||(!finalCheck&&ready)||(finalCheck&&verified))return true;
        if(index==0)visited.clear();
        for(int i=0;i<4&&index<job.sites.size();i++){
            var p=job.sites.get(index);
            var w=job.level(p);
            if(w==null||job.unavailable.contains(p)){job.stalled="交付箱不可达 · "+p.label();return false;}
            if(WorldAccess.state(w,p.pos())==null){
                if(job.approach(p))job.stalled="交付箱未加载 · "+p.label();
                return false;
            }
            if(!inspect(p,at(w,p.pos())))return false;
            visited.add(readIdentity(p));index++;
        }
        if(index<job.sites.size())return false;
        if(images.values().stream().anyMatch(i->!visited.contains(i.identity))){
            job.stalled="交付箱登记已变更";return false;
        }
        index=0;ready=true;verified=finalCheck;
        recount();desk.save();
        desk.log(finalCheck?"delivery.audit":"delivery.baseline",Map.of("bins",images.size(),"observed",desk.checkpoint.shipped));
        return true;
    }
    private String readIdentity(Port p){
        var w=job.level(p);
        return p.dimension()+SupplyScope.parts(w,p.pos()).stream().map(q->q.asLong()+"/"+WorldAccess.id(w.getBlockState(q))).sorted().toList();
    }
    private void record(Map<String,Integer> counts,ItemStack stack){
        if(stack.isEmpty()||PortableStorage.reserved(stack))return;
        for(String k:byItem.getOrDefault(stack.getItem(),List.of())){
            if(same(stack,desk.plan.materials.get(k))){
                counts.merge(k,stack.getCount(),Integer::sum);
                return;
            }
        }
        if(!BoxedItems.shulker(stack)||BoxedItems.named(stack))return;
        var contents=stack.get(net.minecraft.core.component.DataComponents.CONTAINER);
        if(contents==null)return;
        var sample=contents.nonEmptyItemCopyStream().findFirst();
        if(sample.isEmpty())return;
        for(String k:byItem.getOrDefault(sample.get().getItem(),List.of())){
            int n=boxed(stack,desk.plan.materials.get(k));
            if(n>0){counts.merge(k,n,Integer::sum);return;}
        }
    }
    private void recount(){
        for(String k:job.keys)desk.checkpoint.shipped.put(k,Math.min(desk.target(k,desk.need(k)),totals.getOrDefault(k,0)));
    }
    boolean refresh(Port p,Container c){
        if(!inspect(p,c))return false;
        recount();return true;
    }
    Collection<Port> ports(){return images.keySet();}
    // Simulate competing lines against the same partial stacks and empty slots.
    final class Space {
        private final Map<Port,List<ItemStack>> slots=new LinkedHashMap<>();
        Space(){images.forEach((p,image)->slots.put(p,new ArrayList<>(image.slots)));}
        int add(ItemStack s,int wanted){
            int left=wanted;
            for(var e:slots.entrySet()){
                var p=e.getKey();
                if(job.unavailable.contains(p)||images.get(p).shulker&&!s.getItem().canFitInsideContainerItems()
                        ||!MachineAccess.accepts(job.level(p),p.pos(),s,true))continue;
                left-=reserve(e.getValue(),s,left);
                if(left==0)break;
            }
            return wanted-left;
        }
    }
    static int reserve(List<ItemStack> contents,ItemStack s,int wanted){
        int left=wanted;
        for(int pass=0;pass<2&&left>0;pass++)for(int i=0;i<contents.size()&&left>0;i++){
            var t=contents.get(i);
            if(pass==0?!same(t,s):!t.isEmpty())continue;
            int n=Math.min(left,s.getMaxStackSize()-t.getCount());
            if(n>0){contents.set(i,s.copyWithCount(t.getCount()+n));left-=n;}
        }
        return wanted-left;
    }
    int capacity(ItemStack s,int wanted){return new Space().add(s,wanted);}
    boolean fitsBox(ItemStack item,int wanted){
        for(var bag:PortableStorage.bags(job.actor()))for(int i=0;i<limit(bag);i++){
            var stack=bag.getItem(i);int n=boxed(stack,item);
            if(n>0&&n<=wanted&&capacity(stack,1)>0)return true;
        }
        return false;
    }
}
