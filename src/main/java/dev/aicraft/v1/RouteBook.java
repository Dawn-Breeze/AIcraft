package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

final class RouteBook {
    record Point(String id,String dimension,List<Integer> feet,List<Integer> entrance,String region) {
        BlockPos pos() { return at(feet); }
        BlockPos portal() { return entrance==null?null:at(entrance); }
    }
    record Edge(String from,String to,String mode,int ticks,boolean verified) {}
    record Plan(List<Edge> edges,long ticks) {}
    private record State(String node,int pearls) {}
    private record Visit(State state,long cost,List<Edge> path) {}
    private record Saved(Map<String,Point> points,List<Edge> edges) {}
    private final Path file;
    private final Map<String,Point> points=new LinkedHashMap<>();
    private final List<Edge> edges=new ArrayList<>();

    RouteBook(Path dir) {
        file=dir.resolve("routes-v1.json");
        if (Files.exists(file)) try {
            var saved=AICraft.JSON.fromJson(Files.readString(file),Saved.class);
            points.putAll(saved.points());
            edges.addAll(saved.edges());
        } catch (IOException | RuntimeException e) { throw new IllegalStateException("ROUTE_BOOK_UNREADABLE",e); }
    }
    private static BlockPos at(List<Integer> p) { return new BlockPos(p.get(0),p.get(1),p.get(2)); }
    Point point(String id) {
        var p=points.get(id);
        if(p==null) throw new IllegalArgumentException("UNKNOWN_ROUTE_POINT "+id);
        return p;
    }
    void register(Tools tools) {
        tools.register("route.mark","保存本存档地标。id 是唯一名称，pos 省略取机器人足点；dimension 省略取当前维度；entrance 可另给门方块坐标；region 如 roof/interior。","id","pos dimension region entrance",
                (body,args)->Work.immediate(()->mark(body,args)));
        tools.register("route.link","登记一条有向交通连接，from/to 为地标，mode=walk|nether|end|gateway|gateway_pearl。穿门起点须登记 entrance；ticks 可填预计游戏刻。去程和回程分别登记。","from to mode","ticks",
                (body,args)->Work.immediate(()->link(args)));
        tools.register("route.list","分页查地标，可按名称包含 query 筛选。","", "query offset",(body,args)->Work.immediate(()->list(args)));
        tools.register("route.plan","为当前脚位到命名地标 to 或坐标 pos 规划，比较下界中转和地面路线。pos 可附 dimension。maxPearls 默认0。","","to pos dimension maxPearls",
                (body,args)->{
                    var target=destination(body,args);
                    int pearls=budget(body,args);
                    return Work.immediate(()->{
                        var plan=plan(body,target,pearls,Set.of(),null);
                        return plan==null ? Work.Receipt.blocked("NO_KNOWN_CONNECTION") : Work.Receipt.verified(plan);
                    });
                });
        tools.register("route.go","执行到命名地标 to 或坐标 pos 的路线，逐段验收并按实际出口续走。pos 可附 dimension，maxPearls 默认0。","","to pos dimension maxPearls",
                (body,args)->new RouteTravel(this,body,destination(body,args),budget(body,args)));
    }
    private Point destination(RobotBody body,JsonObject args) {
        if(args.has("to")==args.has("pos")) throw new IllegalArgumentException("SPECIFY_POINT_NAME_OR_POS");
        if(args.has("to")) {
            if(args.has("dimension")) throw new IllegalArgumentException("NAMED_POINT_ALREADY_HAS_DIMENSION");
            return point(Tools.string(args,"to",64));
        }
        var dim=args.has("dimension")?Tools.optionalId(args,"dimension"):WorldAccess.dimension(body.player().level());
        return new Point("@destination",dim,WorldAccess.coords(Tools.position(args,"pos")),null,"");
    }
    private static int budget(RobotBody body,JsonObject args) {
        int max=args.has("maxPearls")?Tools.integer(args.get("maxPearls"),"maxPearls",0,16):0;
        var actor=body.player();
        int available=actor.getOffhandItem().is(net.minecraft.world.item.Items.ENDER_PEARL)?actor.getOffhandItem().getCount():0;
        for(int i=0;i<9;i++) {
            var stack=actor.getInventory().getItem(i);
            if(stack.is(net.minecraft.world.item.Items.ENDER_PEARL)) available+=stack.getCount();
        }
        return Math.min(max,available);
    }
    private Work.Receipt mark(RobotBody body,JsonObject args) {
        String id=Tools.string(args,"id",64);
        if (id.equals("@here") || id.equals("@destination")) throw new IllegalArgumentException("RESERVED_POINT_NAME");
        var actor=body.player();
        String dimension=args.has("dimension")?Tools.optionalId(args,"dimension"):WorldAccess.dimension(actor.level());
        var feet=args.has("pos")?Tools.position(args,"pos"):actor.blockPosition();
        if(args.has("dimension") && !args.has("pos")) throw new IllegalArgumentException("DIMENSION_REQUIRES_EXPLICIT_POS");
        String region=args.has("region")?Tools.string(args,"region",48):"";
        var point=new Point(id,dimension,WorldAccess.coords(feet),
                args.has("entrance")?WorldAccess.coords(Tools.position(args,"entrance")):null,region);
        var previous=points.put(id,point);
        if(previous!=null && !previous.equals(point))
            edges.replaceAll(e->e.from().equals(id)||e.to().equals(id)?new Edge(e.from(),e.to(),e.mode(),e.ticks(),false):e);
        save();
        return Work.Receipt.verified(point);
    }
    private Work.Receipt list(JsonObject args) {
        String q=args.has("query")?Tools.string(args,"query",64).toLowerCase(Locale.ROOT):"";
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,1_000_000):0;
        var rows=points.values().stream().filter(p->p.id().toLowerCase(Locale.ROOT).contains(q)).skip(offset).limit(17).toList();
        return Work.Receipt.verified(Map.of("points",rows.stream().limit(16).toList(),"nextOffset",rows.size()>16?offset+16:-1));
    }
    private Work.Receipt link(JsonObject args) {
        var from=point(Tools.string(args,"from",64));
        var to=point(Tools.string(args,"to",64));
        String mode=Tools.string(args,"mode",20);
        boolean same=from.dimension().equals(to.dimension());
        boolean valid=switch(mode) {
            case "walk" -> same;
            case "nether" -> !same && Set.of(from.dimension(),to.dimension()).equals(Set.of("minecraft:overworld","minecraft:the_nether"));
            case "end" -> !same && Set.of(from.dimension(),to.dimension()).equals(Set.of("minecraft:overworld","minecraft:the_end"));
            case "gateway","gateway_pearl" -> same && from.dimension().equals("minecraft:the_end") && from.pos().distSqr(to.pos())>16;
            default -> false;
        };
        if(!valid || from.equals(to) || !mode.equals("walk") && from.portal()==null)
            throw new IllegalArgumentException("INCOMPATIBLE_ROUTE_ENDPOINTS");
        int estimate=args.has("ticks")?Tools.integer(args.get("ticks"),"ticks",1,100000):
                mode.equals("walk")?walkTicks(from.pos(),to.pos()):120;
        var edge=new Edge(from.id(),to.id(),mode,estimate,false);
        replace(edge);
        return Work.Receipt.verified(edge);
    }
    void traversed(Edge edge,int ticks) {
        if (!edge.from().equals("@here") && !edge.to().equals("@destination"))
            replace(new Edge(edge.from(),edge.to(),edge.mode(),edge.verified()?(edge.ticks()*3+ticks)/4:Math.max(1,ticks),true));
    }
    void outletChanged(Edge edge) {
        if(edge.verified()) replace(new Edge(edge.from(),edge.to(),edge.mode(),edge.ticks(),false));
    }
    private void replace(Edge edge) {
        edges.removeIf(e->e.from().equals(edge.from()) && e.to().equals(edge.to()) && e.mode().equals(edge.mode()));
        edges.add(edge);
        save();
    }
    private static int walkTicks(BlockPos a,BlockPos b) { return Math.max(1,(int)(Math.sqrt(a.distSqr(b))*5+Math.abs(a.getY()-b.getY())*3)); }
    Plan plan(RobotBody body,Point target,int pearls,Set<Edge> excluded,Point arrived) {
        var actor=body.player();
        String dim=WorldAccess.dimension(actor.level());
        BlockPos feet=actor.blockPosition();
        var queue=new PriorityQueue<>(Comparator.comparingLong(Visit::cost));
        var best=new HashMap<State,Long>();
        var outgoing=new HashMap<String,List<Edge>>();
        for(var e:edges) outgoing.computeIfAbsent(e.from(),k->new ArrayList<>()).add(e);
        for(var p:points.values()) {
            if(!p.id().equals(target.id()) && p.dimension().equals(target.dimension()) && p.pos().distSqr(target.pos())<=224*224
                    && Math.abs(p.pos().getY()-target.pos().getY())<=20
                    && outgoing.getOrDefault(p.id(),List.of()).stream().noneMatch(e->e.to().equals(target.id())&&e.mode().equals("walk")))
                outgoing.computeIfAbsent(p.id(),k->new ArrayList<>()).add(
                        new Edge(p.id(),target.id(),"walk",walkTicks(p.pos(),target.pos()),false));
        }
        var nearby=points.values().stream().filter(p->p.dimension().equals(dim) && p.pos().distSqr(feet)<=224*224
                && Math.abs(p.pos().getY()-feet.getY())<=20 && !p.id().equals(target.id()))
                .sorted(Comparator.comparingDouble(p->p.pos().distSqr(feet))).limit(16).toList();
        var entry=new ArrayList<Edge>();
        for(var p:nearby) entry.add(new Edge("@here",p.id(),"walk",walkTicks(feet,p.pos()),false));
        points.values().stream().filter(p->p.portal()!=null && p.dimension().equals(dim)
                && Math.abs(p.pos().getY()-feet.getY())<=20 && p.pos().distSqr(feet)<=224*224 && !nearby.contains(p))
                .sorted(Comparator.comparingDouble(p->p.pos().distSqr(feet))).limit(8)
                .forEach(p->entry.add(new Edge("@here",p.id(),"walk",walkTicks(feet,p.pos()),false)));
        if(dim.equals(target.dimension()) && feet.distSqr(target.pos())<=224*224)
            entry.add(new Edge("@here",target.id(),"walk",walkTicks(feet,target.pos()),false));
        outgoing.put("@here",entry);
        var start=new State(arrived!=null?arrived.id():"@here",0);
        best.put(start,0L); queue.add(new Visit(start,0,List.of()));
        while(!queue.isEmpty()) {
            var v=queue.remove();
            if(v.cost()!=best.get(v.state())) continue;
            if(v.state().node().equals(target.id())) return new Plan(v.path(),v.cost());
            for(var e:outgoing.getOrDefault(v.state().node(),List.of())) {
                if(excluded.stream().anyMatch(x->x.from().equals(e.from())&&x.to().equals(e.to())&&x.mode().equals(e.mode()))) continue;
                int used=v.state().pearls()+(e.mode().equals("gateway_pearl")?1:0);
                if(used>pearls) continue;
                var next=new State(e.to(),used);
                long cost=v.cost()+e.ticks()+(e.verified()?0:e.mode().equals("walk")?30:100);
                if(cost>=best.getOrDefault(next,Long.MAX_VALUE)) continue;
                best.put(next,cost);
                var path=new ArrayList<>(v.path()); path.add(e);
                queue.add(new Visit(next,cost,List.copyOf(path)));
            }
        }
        return null;
    }
    private void save() {
        try {
            var temp=file.resolveSibling("routes-v1.pending");
            Files.writeString(temp,AICraft.JSON.toJson(new Saved(points,edges)));
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } catch(IOException e) { throw new IllegalStateException("ROUTE_SAVE_FAILED",e); }
    }
}
