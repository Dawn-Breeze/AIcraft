package dev.aicraft.v1;

import java.util.*;
import java.util.concurrent.*;
import com.google.gson.*;
import net.minecraft.core.*;
import net.minecraft.nbt.*;
import net.minecraft.server.*;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.chunk.storage.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import static dev.aicraft.v1.Warehouse.*;

/** Read-only stock. Overlapping registrations share physical block/entity keys. Snapshots never authorize withdrawal. */
public final class StockIndex {
    record Chunk(String dim,int x,int z){}
    record Area(String owner,String label,String role,BlockPos a,BlockPos b,String machine,int floor){}
    record Snapshot(Map<String,long[]> amounts,List<String> labels,boolean output,boolean unknown,Map<String,Integer> reserve){}
    private static volatile StockIndex current;
    final MinecraftServer server;
    final Map<Chunk,List<Area>> areas=new LinkedHashMap<>();
    final Map<Chunk,Map<String,Snapshot>> cells=new HashMap<>();
    final Set<Chunk> disk=new HashSet<>(),pending=new HashSet<>(),failed=new HashSet<>();
    final Set<Chunk> dirty=new LinkedHashSet<>();
    final Queue<Chunk> rotation=new ArrayDeque<>();
    final Map<Chunk,Set<BlockPos>> changes=new HashMap<>();
    int generation,lastBuild=-1000;
    JsonObject cache;
    boolean rebuild=true;
    StockIndex(MinecraftServer s){server=s;current=this;}
    void close(){if(current==this)current=null;generation++;}
    public static void changed(ServerLevel w,BlockPos p){
        var i=current;
        if(i==null||w.getServer()!=i.server||!i.server.isSameThread())return;
        var k=new Chunk(WorldAccess.dimension(w),p.getX()>>4,p.getZ()>>4);
        if(i.areas.containsKey(k)&&i.areas.get(k).stream().anyMatch(a->inside(p,a.a,a.b)))
            i.changes.computeIfAbsent(k,u->new HashSet<>()).add(p.immutable());
    }
    private void add(String owner,Zone z){add(owner,z,"");}
    private void add(String owner,Zone z,String id){
        var a=z.min();var b=z.max();var area=new Area(owner,z.name,z.role,a,b,id,z.floor);
        for(int x=a.getX()>>4;x<=b.getX()>>4;x++)for(int k=a.getZ()>>4;k<=b.getZ()>>4;k++)
            areas.computeIfAbsent(new Chunk(z.dimension,x,k),n->new ArrayList<>()).add(area);
    }
    void init(ProjectDesk d){
        generation++;areas.clear();cells.clear();disk.clear();pending.clear();dirty.clear();failed.clear();rotation.clear();changes.clear();cache=null;
        for(var entry:d.machines.projectMachines().entrySet()){
            var m=entry.getValue();String name=get(m,"name",entry.getKey());
            for(var z:zones(m))if(!z.role.equals("保护范围"))add(name,z,entry.getKey());
            for(String k:List.of("supplies","products"))if(m.has(k)&&m.get(k).isJsonObject()){
                var a=m.getAsJsonObject(k);var z=new Zone();z.dimension=get(a,"dimension","");
                z.a=xyz(Tools.position(a,"min"));z.b=xyz(Tools.position(a,"max"));z.role=z.name=k.equals("products")?"成品":"运行补充";add(name,z);
            }
        }
        for(var p:d.config.ports)if(!p.furnace()){
            var z=new Zone();z.a=z.b=xyz(p.pos());z.name=p.label();z.role=p.site()?"工地":"取货";z.dimension=p.dimension();add("工程",z);
            var l=MachineFiles.level(server,z.dimension);
            for(var part:SupplyScope.parts(l,p.pos()))if(!part.equals(p.pos())){z.a=z.b=xyz(part);add("工程",z);}
        }
        dirty.addAll(areas.keySet());rotation.addAll(dirty);rebuild=false;
    }
    void tick(ProjectDesk d){
        if(rebuild)init(d);
        int now=server.getTickCount();
        if(now%5==0){
            var it=changes.entrySet().iterator();int limit=80;
            while(it.hasNext()&&limit>0){
                var e=it.next();var k=e.getKey();var world=MachineFiles.level(server,k.dim);
                if(world==null||disk.contains(k)||!cells.containsKey(k)||world.getChunkSource().getChunkNow(k.x,k.z)==null){dirty.add(k);it.remove();continue;}
                var ps=e.getValue().iterator();
                while(ps.hasNext()&&limit-->0){
                    var p=ps.next();ps.remove();var bin=world.getBlockEntity(p);var map=cells.get(k);
                    map.remove(xyz(p));
                    if(bin instanceof Container c)capture(k,p,xyz(p),c,map);
                }
                if(e.getValue().isEmpty())it.remove();
            }
        }
        if(!rotation.isEmpty()&&now%10==0){
            int n=Math.min(8,Math.max(1,(rotation.size()+39)/40));
            while(n-->0){
                var k=rotation.remove();rotation.add(k);
                var l=MachineFiles.level(server,k.dim);
                boolean live=l!=null&&l.getChunkSource().getChunkNow(k.x,k.z)!=null;
                if(live||!disk.contains(k))dirty.add(k);
            }
        }
        for(int i=0;i<2&&!dirty.isEmpty()&&pending.size()<8;i++){
            var it=dirty.iterator();var k=it.next();it.remove();
            try{refresh(k);}catch(RuntimeException ex){failed.add(k);cells.remove(k);disk.add(k);AICraft.LOG.warn("库存区读取失败 {}",k,ex);}
        }
    }
    private static void sum(Map<String,long[]> map,ItemStack s){
        if(s.isEmpty())return;
        var box=BoxedItems.contents(s);
        String key=box==null?WorldAccess.item(s):box.item();
        var n=map.computeIfAbsent(key,v->new long[3]);
        if(box==null)n[0]+=s.getCount();else if(box.full())n[1]+=s.getCount();else n[2]+=(long)box.contents()*s.getCount();
    }
    private Snapshot snap(Chunk k,BlockPos p,Map<String,long[]> map,boolean unknown){
        var names=new ArrayList<String>();boolean output=false;var reserve=new HashMap<String,Integer>();
        for(var area:areas.get(k))if(inside(p,area.a,area.b)){
            if(area.role.equals("只读库存"))reserve.merge(area.machine,area.floor,Math::max);
            names.add(area.owner+" / "+area.label+" · "+area.role);
            if(Set.of("成品","取货","满盒取货","手动散货","自动换盒","装盒输出").contains(area.role))output=true;
        }
        return names.isEmpty()?null:new Snapshot(map,names,output,unknown,reserve);
    }
    private void capture(Chunk k,BlockPos p,String key,Container c,Map<String,Snapshot> map){
        var s=snap(k,p,new TreeMap<>(),!safe(c));if(s==null)return;
        if(!s.unknown)for(int i=0;i<c.getContainerSize();i++)sum(s.amounts,c.getItem(i));
        map.put(key,s);
    }
    private void refresh(Chunk k){
        var w=MachineFiles.level(server,k.dim);
        if(w==null){failed.add(k);disk.add(k);return;}
        var ch=w.getChunkSource().getChunkNow(k.x,k.z);
        if(ch==null){readDisk(k,w);return;}
        var map=new HashMap<String,Snapshot>();
        for(var e:ch.getBlockEntities().entrySet())if(e.getValue() instanceof Container c)capture(k,e.getKey(),xyz(e.getKey()),c,map);
        int x=k.x<<4,z=k.z<<4;
        for(var e:w.getEntities((Entity)null,new AABB(x,w.getMinY(),z,x+16,w.getMaxY()+1,z+16),v->v instanceof Container)){
            var p=e.blockPosition();if((p.getX()>>4)==k.x&&(p.getZ()>>4)==k.z)capture(k,p,e.getUUID().toString(),(Container)e,map);
        }
        cells.put(k,map);disk.remove(k);failed.remove(k);
    }
    private static Object field(Object o,String key)throws ReflectiveOperationException{
        var f=o.getClass().getDeclaredField(key);f.setAccessible(true);return f.get(o);
    }
    private void readDisk(Chunk k,ServerLevel w){
        if(!pending.add(k))return;
        int epoch=generation;disk.add(k);cells.remove(k);
        var cp=new ChunkPos(k.x,k.z);
        var blocks=w.getChunkSource().chunkMap.read(cp);
        CompletableFuture<Optional<CompoundTag>> ents;
        try{
            var store=field(field(w,"entityManager"),"permanentStorage");
            ents=((SimpleRegionStorage)field(store,"simpleRegionStorage")).read(cp);
        }catch(ReflectiveOperationException|RuntimeException ex){ents=CompletableFuture.completedFuture(Optional.empty());failed.add(k);}
        blocks.thenCombine(ents,(b,e)->List.of(b,e)).whenCompleteAsync((pair,error)->{
            if(epoch!=generation)return;
            pending.remove(k);
            if(w.getChunkSource().getChunkNow(k.x,k.z)!=null){dirty.add(k);return;}
            if(error!=null||pair.getFirst().isEmpty()){failed.add(k);return;}
            var map=new HashMap<String,Snapshot>();
            try{
                for(int i=0;i<2;i++)if(pair.get(i).isPresent()){
                    for(var raw:pair.get(i).get().getListOrEmpty(i==0?"block_entities":"Entities")){
                        if(!(raw instanceof CompoundTag tag)||!tag.contains("Items")&&!tag.contains("LootTable"))continue;
                        var v=tag.getListOrEmpty("Pos");
                        var p=i==0?new BlockPos(tag.getIntOr("x",0),tag.getIntOr("y",0),tag.getIntOr("z",0)):
                            BlockPos.containing(v.getDoubleOr(0,0),v.getDoubleOr(1,0),v.getDoubleOr(2,0));
                        var snap=snap(k,p,new TreeMap<>(),tag.contains("LootTable")||tag.contains("lock"));
                        if(snap==null)continue;
                        if(!snap.unknown)for(var stack:tag.getListOrEmpty("Items"))
                            sum(snap.amounts,ItemStack.CODEC.parse(w.registryAccess().createSerializationContext(NbtOps.INSTANCE),stack).getOrThrow());
                        map.put(i==0?xyz(p):tag.get("UUID")+"",snap);
                    }
                }
                cells.put(k,map);
            }catch(RuntimeException ex){failed.add(k);}
        },server);
    }
    long replenishable(String machine,String item){
        long n=0;int floor=0;
        for(var map:cells.values())for(var s:map.values()){
            if(s.output||s.unknown||!s.reserve.containsKey(machine))continue;
            var row=s.amounts.get(item);if(row==null)continue;
            n+=row[1];floor=Math.max(floor,s.reserve.get(machine));
        }
        return Math.max(0,n-floor);
    }
    Work.Receipt query(String item,int offset){
        var data=report();
        var totals=data.getAsJsonObject("totals").getAsJsonArray(item);
        if(totals==null)totals=AICraft.JSON.toJsonTree(new long[6]).getAsJsonArray();
        var places=data.getAsJsonObject("locations").getAsJsonArray(item);
        var page=new ArrayList<String>();
        if(places!=null)for(int i=offset;i<Math.min(places.size(),offset+10);i++)page.add(places.get(i).getAsString());
        var result=new LinkedHashMap<String,Object>();
        result.put("item",item);result.put("loose",totals.get(0));result.put("boxes",totals.get(1));result.put("partialContents",totals.get(2));
        result.put("outletLoose",totals.get(3));result.put("outletBoxes",totals.get(4));result.put("includesSnapshot",totals.get(5).getAsInt()!=0);
        result.put("locations",page);result.put("unread",data.get("unread"));result.put("pending",data.get("pending"));
        if(places!=null&&offset+10<places.size())result.put("nextOffset",offset+10);
        return Work.Receipt.verified(result);
    }
    JsonObject report(){
        int now=server.getTickCount();
        if(cache!=null&&now-lastBuild<20)return cache.deepCopy();
        var sizes=new HashMap<String,Integer>();
        var totals=new TreeMap<String,long[]>();var locations=new TreeMap<String,List<String>>();var seen=new HashSet<String>();
        int unread=0;
        for(var entry:cells.entrySet())for(var e:entry.getValue().entrySet()){
            var k=entry.getKey();if(!seen.add(k.dim+"/"+e.getKey()))continue;
            var s=e.getValue();if(s.unknown){unread++;continue;}
            s.amounts.forEach((id,n)->{
                var t=totals.computeIfAbsent(id,f->new long[6]);
                for(int i=0;i<3;i++)t[i]+=n[i];
                if(disk.contains(k))t[5]=1;
                else if(s.output){t[3]+=n[0];t[4]+=n[1];}
                var list=locations.computeIfAbsent(id,f->new ArrayList<>());
                int size=sizes.computeIfAbsent(id,k2->AssemblyStation.stack(k2).getMaxStackSize());
                String stacks=size>1&&n[0]>=size?"（"+n[0]/size+" 组"+(n[0]%size==0?"":" + "+n[0]%size+" 个")+"）":"";
                if(list.size()<100)list.add((disk.contains(k)?"快照 ":"实时 ")+String.join("、",s.labels)+" · "+k.dim+" "+e.getKey()+" · 散 "+n[0]+stacks+" 满盒 "+n[1]+" 其他盒内 "+n[2]);
            });
        }
        lastBuild=now;
        cache=AICraft.JSON.toJsonTree(Map.of("totals",totals,"locations",locations,"pending",pending.size()+dirty.size(),"unread",unread+failed.size(),"chunks",areas.size())).getAsJsonObject();
        return cache.deepCopy();
    }
}
