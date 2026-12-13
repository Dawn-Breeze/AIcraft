package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.block.entity.*;
import static dev.aicraft.v1.ProjectStock.*;

/** Search loaded chunks in bounded slices. A discovered bin is a hint, never proof of delivery. */
final class SupplySearch {
    record Chunk(String dim,int x,int z){}
    record Point(String dim,BlockPos pos){}
    final ProjectSupply job;
    final ProjectDesk d;
    final SupplyScope scope;
    final Set<Point> centers=new LinkedHashSet<>(),seen=new HashSet<>();
    final Set<Chunk> chunks=new LinkedHashSet<>();
    final Deque<Point> candidates=new ArrayDeque<>();
    final Map<String,Integer> skipped=new TreeMap<>();
    final Map<Port,Set<String>> contents=new HashMap<>();
    boolean done;

    SupplySearch(ProjectSupply job){
        this.job=job;d=job.desk;scope=d.config.scope;
        if(!scope.discover(d)||d.order.stagedOnly){done=true;return;}
        var actor=job.actor();
        centers.add(new Point(WorldAccess.dimension(actor.level()),actor.blockPosition().immutable()));
        if(d.origin!=null)centers.add(new Point(d.originDim,d.origin));
        if(d.plan.order.length!=0)centers.add(new Point(d.plan.spec.dimension(),d.plan.spec.main().origin()));
        for(var site:job.sites)centers.add(new Point(site.dimension(),site.pos()));
        if(scope.mode.equals("areas")){
            for(var a:scope.areas)if(!a.deny())region(a.dimension(),a.x(),a.z(),a.u(),a.w());
        }else for(var c:centers){
            var p=c.pos();int r=scope.radius;
            region(c.dim(),p.getX()-r,p.getZ()-r,p.getX()+r,p.getZ()+r);
        }
        for(var c:centers)for(String kind:List.of("barrel","chest"))
            for(var m:d.memory.recall(c.dim(),c.pos(),"minecraft:"+kind,"block",12))
                candidates.add(new Point(c.dim(),Tools.position(m,"position")));
        d.log("search.start",Map.of("centers",centers.stream().map(c->c.dim()+" "+c.pos().toShortString()).toList(),
                "chunks",chunks.size(),"memory",candidates.size(),"registeredAndOutputs",job.sources));
    }
    private void region(String dim,int x,int z,int u,int w){
        for(int i=x>>4;i<=u>>4;i++)for(int j=z>>4;j<=w>>4;j++)chunks.add(new Chunk(dim,i,j));
    }
    private void skip(String why){skipped.merge(why,1,Integer::sum);}
    boolean tick(){
        if(done)return false;
        d.status="搜索现成成品 · 剩余 "+chunks.size()+" 区块";
        for(int i=0;i<8&&!chunks.isEmpty()&&candidates.size()<128;i++){
            var it=chunks.iterator();var c=it.next();it.remove();
            var world=MachineFiles.level(d.server,c.dim());
            var chunk=world==null?null:world.getChunkSource().getChunkNow(c.x(),c.z());
            if(chunk==null){skip("chunk_unloaded");continue;}
            for(var e:chunk.getBlockEntities().entrySet()){
                if(!(e.getValue() instanceof ChestBlockEntity||e.getValue() instanceof BarrelBlockEntity||e.getValue() instanceof ShulkerBoxBlockEntity))continue;
                var p=e.getKey();
                if(scope.mode.equals("areas")||centers.stream().anyMatch(k->k.dim().equals(c.dim())&&k.pos().distSqr(p)<=scope.radius*scope.radius))
                    candidates.add(new Point(c.dim(),p.immutable()));
            }
        }
        for(int i=0;i<32&&!candidates.isEmpty();i++)inspect(candidates.remove());
        if(!chunks.isEmpty()||!candidates.isEmpty())return true;
        done=true;
        d.log("search.end",Map.of("discovered",contents.size(),"sources",job.sources.size(),"skipped",skipped));
        d.note("成品搜索 · 自动发现 "+contents.size()+" 个容器 · 可选货源 "+job.sources.size()+" 个");
        return false;
    }
    private void inspect(Point k){
        if(!seen.add(k))return;
        var p=k.pos();var world=MachineFiles.level(d.server,k.dim());
        if(!scope.allows(k.dim(),p)){skip("outside_scope");return;}
        if(world==null||WorldAccess.state(world,p)==null){skip("memory_unloaded");return;}
        var port=new Port("stock",k.dim(),p.getX(),p.getY(),p.getZ(),0,0,"");
        if(!scope.permits(d,port)){skip("reserved_or_unsafe");return;}
        for(var part:SupplyScope.parts(world,p))seen.add(new Point(k.dim(),part));
        var bin=at(world,p);
        if(bin==null){skip("unreadable");return;}
        var ids=new HashSet<String>();
        var matches=new TreeMap<String,Integer>();
        for(int i=0;i<bin.getContainerSize();i++){
            var s=bin.getItem(i);if(s.isEmpty())continue;
            ids.add(WorldAccess.item(s));
            String key=d.material(s);
            if(d.plan.materials.containsKey(key)&&same(s,d.plan.materials.get(key)))matches.merge(key,s.getCount(),Integer::sum);
            if(s.has(net.minecraft.core.component.DataComponents.CONTAINER))ids.add("*");
        }
        contents.put(port,ids);job.sources.add(port);
        if(!matches.isEmpty())d.log("search.match",Map.of("port",port,"items",matches));
    }
    boolean possible(Port p,String id){
        var set=contents.get(p);
        return set==null||set.contains("*")||set.contains(id);
    }
}
