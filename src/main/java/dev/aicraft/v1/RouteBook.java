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
    private record Trip(Point origin,Point destination,List<String> passed) {}
    private record Saved(Map<String,Point> points,List<Edge> edges,Trip lastTrip) {}
    private final Path file;
    private final Map<String,Point> points=new LinkedHashMap<>();
    private final List<Edge> edges=new ArrayList<>();
    private Trip lastTrip;

    RouteBook(Path dir) {
        file=dir.resolve("routes-v1.json");
        if (Files.exists(file)) try {
            var saved=AICraft.JSON.fromJson(Files.readString(file),Saved.class);
            points.putAll(saved.points());
            edges.addAll(saved.edges());
            lastTrip=saved.lastTrip();
        } catch (IOException | RuntimeException e) { throw new IllegalStateException("ROUTE_BOOK_UNREADABLE",e); }
    }
    private static BlockPos at(List<Integer> p) { return new BlockPos(p.get(0),p.get(1),p.get(2)); }
    Point point(String id) {
        var p=points.get(id);
        if(p==null) throw new IllegalArgumentException("UNKNOWN_ROUTE_POINT "+id);
        return p;
    }
    void register(Tools tools) {
        tools.register("route.mark","保存本存档地标。id 是唯一名称，pos 省略取机器人足点；dimension 默认当前维度；entrance 可另给门方块坐标；region 如 roof/interior。移动已有地标需要显式 replace=true。","id","pos dimension region entrance replace",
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
        tools.register("route.cross","穿过当前维度已发现的下界传送门 pos。等待原版冷却和抵达，从门里撤到安全位置，记录实测有向连接。","pos","",
                (body,args)->new PortalCrossing(body,Tools.position(args,"pos")));
        tools.register("route.history","查询本存档最近一次完成的 route.go 或 route.back 行程。","","",
                (body,args)->Work.immediate(()->lastTrip==null?Work.Receipt.blocked("NO_COMPLETED_TRIP"):Work.Receipt.verified(lastTrip)));
        tools.register("route.back","按当前脚位和已知方向返回最近一次完成的路线起点。maxPearls 默认 0。","","maxPearls",
                (body,args)->lastTrip==null?Work.immediate(()->Work.Receipt.blocked("NO_COMPLETED_TRIP")):
                        new RouteTravel(this,body,lastTrip.origin(),budget(body,args)));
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
        var previous=points.get(id);
        if (previous!=null && !previous.equals(point) && (!args.has("replace") || !Tools.bool(args,"replace")))
            return Work.Receipt.blocked("ROUTE_POINT_EXISTS",previous);
        points.put(id,point);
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
    Map<String,Object> observedPortal(RobotBody body,PortalTransit.Arrival arrival) {
        var departure=arrival.departure();
        var data=new LinkedHashMap<String,Object>();
        data.put("mode",departure.mode());
        data.put("fromDimension",WorldAccess.dimension(departure.world()));
        data.put("entry",WorldAccess.coords(departure.entry()));
        data.put("dimension",WorldAccess.dimension(arrival.world()));
        data.put("feet",WorldAccess.coords(arrival.feet()));
        data.put("gameTime",departure.gameTime());
        if (!departure.mode().equals("nether")) return data;
        var approach=PortalCrossing.approachStand(departure.world(),body.player(),departure.entry());
        var from=endpoint(departure.world(),departure.entry(),approach==null?departure.entry():approach);
        var outlet=PortalCrossing.nearbyPortal(arrival.world(),arrival.feet());
        if (outlet==null) {
            save();
            return data;
        }
        var to=endpoint(arrival.world(),outlet,arrival.feet());
        data.put("from",from.id());
        data.put("to",to.id());
        edges.removeIf(e->e.from().equals(from.id()) && e.mode().equals("nether") && !e.to().equals(to.id()));
        var actual=edges.stream().filter(e->e.from().equals(from.id()) && e.to().equals(to.id()) && e.mode().equals("nether"))
                .findFirst().orElse(new Edge(from.id(),to.id(),"nether",120,false));
        replace(new Edge(from.id(),to.id(),"nether",actual.ticks(),true));
        return data;
    }

    void arrived(Point origin,Point destination,List<String> passed) {
        lastTrip=new Trip(origin,destination,List.copyOf(passed));
        save();
    }

    private Point endpoint(net.minecraft.server.level.ServerLevel world,BlockPos portal,BlockPos feet) {
        var canonical=PortalCrossing.canonical(world,portal);
        String dim=WorldAccess.dimension(world);
        var existing=points.values().stream().filter(p->p.portal()!=null && p.dimension().equals(dim)
                && PortalCrossing.canonical(world,p.portal()).equals(canonical)).findFirst().orElse(null);
        if (existing!=null) return existing;
        String id="@portal/"+dim+"/"+canonical.getX()+","+canonical.getY()+","+canonical.getZ();
        var point=new Point(id,dim,WorldAccess.coords(feet),WorldAccess.coords(canonical),"");
        points.put(id,point);
        return point;
    }

    void clearedPortal(RobotBody body,PortalTransit.Arrival arrival) {
        if (arrival==null || !arrival.departure().mode().equals("nether") || body.player().level()!=arrival.world()) return;
        var outlet=PortalCrossing.nearbyPortal(arrival.world(),arrival.feet());
        if (outlet==null || !PortalCrossing.safe(body.player(),body.player().blockPosition())) return;
        var point=endpoint(arrival.world(),outlet,arrival.feet());
        if (!point.id().startsWith("@portal/") || point.pos().equals(body.player().blockPosition())) return;
        points.put(point.id(),new Point(point.id(),point.dimension(),WorldAccess.coords(body.player().blockPosition()),point.entrance(),point.region()));
        save();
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
        // Portal stations can be joined locally as needed, then a successful leg records the edge.
        for (var station:points.values()) {
            if (station.portal()==null) continue;
            var local=outgoing.computeIfAbsent(station.id(),ignored->new ArrayList<>());
            points.values().stream().filter(next->next.portal()!=null && !station.id().equals(next.id())
                            && station.dimension().equals(next.dimension()) && station.pos().distSqr(next.pos())<=96*96
                            && Math.abs(station.pos().getY()-next.pos().getY())<=12)
                    .sorted(Comparator.comparingDouble(next->station.pos().distSqr(next.pos()))).limit(6)
                    .filter(next->local.stream().noneMatch(edge->edge.to().equals(next.id()) && edge.mode().equals("walk")))
                    .forEach(next->local.add(new Edge(station.id(),next.id(),"walk",walkTicks(station.pos(),next.pos()),false)));
        }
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
                long cost=v.cost()+e.ticks()+(e.verified()?0:e.mode().equals("walk")?90:180);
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
            Files.writeString(temp,AICraft.JSON.toJson(new Saved(points,edges,lastTrip)));
            try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
        } catch(IOException e) { throw new IllegalStateException("ROUTE_SAVE_FAILED",e); }
    }
}
