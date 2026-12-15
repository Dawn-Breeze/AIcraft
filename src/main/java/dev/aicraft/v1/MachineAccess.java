package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.phys.*;
import static dev.aicraft.v1.Warehouse.*;

/** Per-save permission map. A walking surface never grants inventory access. */
public final class MachineAccess {
    private record Area(String dim,BlockPos a,BlockPos b,String role){
        boolean at(String d,BlockPos p){return dim.equals(d)&&inside(p,a,b);}
    }
    private record Site(List<Area> areas,Set<Long> feet,String dim,Set<Long> controls,List<Zone> zones){}
    private static final Map<MinecraftServer,Map<String,Site>> sites=new WeakHashMap<>();
    static void remove(MinecraftServer s,String id){var map=sites.get(s);if(map!=null)map.remove(id);}
    static void register(MinecraftServer server,String id,JsonObject m){
        var dim=get(m,"dimension","minecraft:overworld");
        var areas=new ArrayList<Area>();
        var feet=new HashSet<Long>();
        var controls=new HashSet<Long>();
        for(var z:zones(m))areas.add(new Area(z.dimension,z.min(),z.max(),z.role));
        for(var k:List.of("supplies","products"))if(m.has(k)&&m.get(k).isJsonObject()){
            var z=m.getAsJsonObject(k);
            areas.add(new Area(get(z,"dimension",dim),Tools.position(z,"min"),Tools.position(z,"max"),k.equals("products")?"成品":"运行补充"));
        }
        if(m.has("station")){
            var cfg=AICraft.JSON.fromJson(m.get("station"),AssemblyStation.Config.class);
            var z=new Zone();z.a=cfg.a;z.b=cfg.b;areas.add(new Area(dim,z.min(),z.max(),"投料"));
        }
        if((!m.has("platforms")||m.getAsJsonArray("platforms").isEmpty())&&m.has("anchorConfirmed")){
            var l=MachineFiles.level(server,dim);
            if(l!=null)feet.addAll(autoFeet(l,m));
        }
        if(m.has("platforms"))for(var el:m.getAsJsonArray("platforms")){
            var card=el.getAsJsonObject();
            for(var v:card.getAsJsonArray("feet"))feet.add(v.getAsLong());
        }
        for(String key:List.of("on","off","runSteps","shutdownPlan"))if(m.has(key)&&m.get(key).isJsonArray())
            for(var step:m.getAsJsonArray(key))control(step.getAsString(),controls);
        for(var plan:plans(m))for(var script:List.of(plan.on,plan.run,plan.off))script.lines().forEach(v->control(v,controls));
        for(var z:zones(m))if(dim.equals(z.dimension))z.dispatchSteps().lines().forEach(v->control(v,controls));
        // Fallback protection for legacy profiles that have no explicit envelope.
        if(areas.stream().noneMatch(a->a.role.equals("保护范围"))){
            for(var a:List.copyOf(areas))areas.add(new Area(a.dim,a.a.offset(-2,-6,-2),a.b.offset(2,2,2),"保护范围"));
            if(m.has("anchorConfirmed")){
                var p=Tools.position(m,"anchor");
                areas.add(new Area(dim,p.offset(-4,-5,-4),p.offset(4,3,4),"保护范围"));
            }
        }
        sites.computeIfAbsent(server,k->new LinkedHashMap<>()).put(id,new Site(areas,feet,dim,controls,zones(m)));
    }
    static Set<Long> platform(ServerLevel level,String id){
        var site=sites.getOrDefault(level.getServer(),Map.of()).get(id);
        return site!=null&&site.dim.equals(WorldAccess.dimension(level))?site.feet:Set.of();
    }
    static int feetCount(MinecraftServer server,String id){
        var site=sites.getOrDefault(server,Map.of()).get(id);
        return site==null?0:site.feet.size();
    }
    // SERVER_STARTED often runs before the owner and the machine chunks are loaded.
    static int refresh(MinecraftServer server,String id,JsonObject data){
        var site=sites.getOrDefault(server,Map.of()).get(id);
        if(site==null||!site.feet.isEmpty()||!data.has("anchorConfirmed")
                ||data.has("platforms")&&!data.getAsJsonArray("platforms").isEmpty())return 0;
        var level=MachineFiles.level(server,site.dim);
        if(level==null||!level.isLoaded(Tools.position(data,"anchor")))return 0;
        site.feet.addAll(autoFeet(level,data));
        return site.feet.size();
    }
    private static Set<Long> autoFeet(ServerLevel l,JsonObject m){
        var anchor=Tools.position(m,"anchor");
        var seed=m.has("walkSeed")?Tools.position(m,"walkSeed"):anchor;
        if(!Double.isFinite(surface(l,seed))){
            // Old archives sometimes point at the chest. Prefer a nearby player's actual footing.
            var candidate=l.players().stream().filter(p->p.blockPosition().distSqr(anchor)<=64&&Double.isFinite(surface(l,p.blockPosition())))
                .min(Comparator.comparingDouble(p->p.blockPosition().distSqr(anchor)));
            if(candidate.isEmpty())return Set.of();
            seed=candidate.get().blockPosition();
        }
        try{return scan(l,seed,16);}
        catch(IllegalArgumentException large){return scan(l,seed,8);}
    }
    private static void control(String step,Set<Long> out){
        if(step.startsWith("pose ")&&step.contains(" | "))step=step.substring(step.indexOf(" | ")+3);
        String[] a=step.strip().split("\\s+");
        if(a.length>=4&&Set.of("lever","button","left","right","entity","walk").contains(a[0]))
            try{out.add(pos(String.join(" ",Arrays.copyOfRange(a,a.length-3,a.length))).asLong());}catch(IllegalArgumentException ignored){}
    }
    private static Collection<Site> all(ServerLevel l){return sites.getOrDefault(l.getServer(),Map.of()).values();}
    private static boolean contains(Site s,String d,BlockPos p){
        if(s.dim.equals(d)&&(s.controls.contains(p.asLong())||s.feet.contains(p.asLong())||s.feet.contains(p.above().asLong())))return true;
        for(var a:s.areas)if(a.at(d,p))return true;
        return false;
    }
    static boolean near(ServerLevel world,BlockPos p,int radius){
        var dim=WorldAccess.dimension(world);
        for(var site:all(world)){
            for(var a:site.areas)if(a.dim.equals(dim)){
                long x=Math.max(0,Math.max(a.a.getX()-p.getX(),p.getX()-a.b.getX()));
                long y=Math.max(0,Math.max(a.a.getY()-p.getY(),p.getY()-a.b.getY()));
                long z=Math.max(0,Math.max(a.a.getZ()-p.getZ(),p.getZ()-a.b.getZ()));
                if(x*x+y*y+z*z<=radius*radius)return true;
            }
            if(site.dim.equals(dim)){
                for(long control:site.controls)if(p.distSqr(BlockPos.of(control))<=radius*radius)return true;
                if(site.areas.isEmpty())for(long foot:site.feet)if(p.distSqr(BlockPos.of(foot))<=radius*radius)return true;
            }
        }
        return false;
    }
    public static boolean protectedAt(ServerLevel l,BlockPos p){
        String d=WorldAccess.dimension(l);for(var s:all(l))if(contains(s,d,p))return true;
        return false;
    }
    static boolean accepts(ServerLevel l,BlockPos p,net.minecraft.world.item.ItemStack stack,boolean put){
        String d=WorldAccess.dimension(l);
        for(var site:all(l))for(var z:site.zones){
            if(!d.equals(z.dimension)||!z.has(p))continue;
            if(put&&z.role.equals("存入")&&(!z.method.equals("容器")||z.triggers()||!z.accepts(stack)))return false;
            if(put&&Set.of("运行补充","投料").contains(z.role)){
                var box=BoxedItems.contents(stack);
                if(z.mode.equals("满盒")?(box==null||!box.full()||!z.supports(box.item())):!z.supports(WorldAccess.item(stack)))return false;
            }
            if(!put&&z.source()&&(!z.accepts(stack)||z.bulk()&&!BoxedItems.standard(stack)))return false;
        }
        return true;
    }
    static boolean permitted(ServerLevel l,BlockPos p,String mode){
        for(var q:SupplyScope.parts(l,p))if(!point(l,q,mode))return false;
        return true;
    }
    static boolean point(ServerLevel l,BlockPos p,String mode){
        String d=WorldAccess.dimension(l);boolean guarded=false;
        for(var s:all(l)){
            if(!contains(s,d,p))continue;
            guarded=true;
            for(var a:s.areas)if(a.at(d,p)&&!a.role.equals("保护范围")){
                if(mode.equals("read"))return true;
                if(mode.equals("take")&&Set.of("取货","满盒取货","手动散货","自动换盒","成品","机器人补给","装盒输出").contains(a.role))return true;
                if(mode.equals("put")&&Set.of("存入","投料","运行补充","空盒供应").contains(a.role))return true;
            }
        }
        return !guarded && !WorldGuard.nearCircuit(l,p,1);
    }
    public static boolean path(ServerLevel l,BlockPos p){
        if(RecordedWalk.active(l,p))return true;
        String d=WorldAccess.dimension(l);
        for(var s:all(l))if(contains(s,d,p)&&(!s.dim.equals(d)||!s.feet.contains(p.asLong()))){
            if(s.dim.equals(d)&&s.feet.contains(p.below().asLong())&&l.isLoaded(p.below())&&l.getBlockState(p.below()).getBlock() instanceof SlabBlock)continue;
            return false;
        }
        return true;
    }
    static boolean stance(ServerLevel l,BlockPos p,BlockPos target){
        String d=WorldAccess.dimension(l);
        if(!path(l,p))return false;
        for(var s:all(l))if(s.dim.equals(d)&&!s.feet.isEmpty()&&
                (s.controls.contains(target.asLong())||s.areas.stream().anyMatch(a->!a.role.equals("保护范围")&&a.at(d,target)))){
            if(!s.feet.contains(p.asLong())||!Double.isFinite(surface(l,p)))return false;
        }
        return true;
    }
    static boolean close(ServerPlayer actor,BlockPos pos){
        var l=actor.level();
        if(!stance(l,actor.blockPosition(),pos))return false;
        for(var p:SupplyScope.parts(l,pos))if(l.mayInteract(actor,p)&&actor.isWithinBlockInteractionRange(p,0))return true;
        return false;
    }
    static Navigation approach(RobotBody b,BlockPos p){
        var actor=b.player();
        var parts=SupplyScope.parts(actor.level(),p);
        var near=parts.stream().min(Comparator.comparingDouble(q->new AABB(q).distanceToSqr(actor.getEyePosition()))).orElse(p);
        return new Navigation(b,near,Navigation.Mode.TOUCH,null).traversalOnly();
    }
    // The cell contains the player's feet. Slabs and carpets may put the feet above its lower face.
    static double surface(ServerLevel l,BlockPos p){
        for(int i=-1;i<=1;i++){
            var q=p.above(i);var st=WorldAccess.state(l,q);
            if(st==null||!st.getFluidState().isEmpty()||st.getBlock() instanceof BasePressurePlateBlock
                ||st.getBlock() instanceof TripWireBlock||st.is(Blocks.MAGMA_BLOCK)||st.is(Blocks.CACTUS)
                ||st.is(Blocks.FIRE)||st.is(Blocks.POWDER_SNOW)||st.getBlock() instanceof DiodeBlock
                ||st.is(Blocks.REDSTONE_WIRE))return Double.NaN;
        }
        var at=l.getBlockState(p).getCollisionShape(l,p);
        var base=l.getBlockState(p.below()).getCollisionShape(l,p.below());
        double y=p.getY();
        if(l.getBlockEntity(p) instanceof net.minecraft.world.Container||l.getBlockEntity(p.below()) instanceof net.minecraft.world.Container)return Double.NaN;
        if(!at.isEmpty())y+=at.max(Direction.Axis.Y);
        else if(base.isEmpty()||base.max(Direction.Axis.Y)!=1)return Double.NaN;
        if(y>=p.getY()+1||!l.noCollision(new AABB(p.getX()+.2,y+.001,p.getZ()+.2,p.getX()+.8,y+1.8,p.getZ()+.8)))return Double.NaN;
        return y;
    }
    static Set<Long> scan(ServerLevel l,BlockPos seed,int radius){
        if(radius<1||radius>32)throw new IllegalArgumentException("平台半径应为 1–32");
        var seen=new LinkedHashSet<Long>();var queue=new ArrayDeque<BlockPos>();
        if(!Double.isFinite(surface(l,seed)))throw new IllegalArgumentException("起点不可站立，请填写脚部坐标");
        queue.add(seed);seen.add(seed.asLong());
        while(!queue.isEmpty()){
            var p=queue.remove();double y=surface(l,p);
            for(var d:Direction.Plane.HORIZONTAL)for(int dy:new int[]{0,1,-1}){
                var q=p.relative(d).above(dy);
                if(seen.contains(q.asLong())||Math.abs(q.getX()-seed.getX())>radius||Math.abs(q.getZ()-seed.getZ())>radius||Math.abs(q.getY()-seed.getY())>2)continue;
                double next=surface(l,q);
                if(!Double.isFinite(next)||Math.abs(next-y)>1.001)continue;
                if(Math.abs(next-y)>.6&&!l.noCollision(new AABB(Math.min(p.getX(),q.getX())+.2,Math.max(y,next)+.01,Math.min(p.getZ(),q.getZ())+.2,
                    Math.max(p.getX(),q.getX())+.8,Math.max(y,next)+2.1,Math.max(p.getZ(),q.getZ())+.8)))continue;
                if(seen.size()>=4096)throw new IllegalArgumentException("平台超过 4096 格，请缩小半径");
                seen.add(q.asLong());queue.add(q);break;
            }
        }
        return seen;
    }
}
