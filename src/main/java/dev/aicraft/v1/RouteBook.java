package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.text.Normalizer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

final class RouteBook {
    record Landmark(String name,List<String> aliases,List<Integer> anchor,String anchorBlock,
                    List<Integer> support,String supportBlock,String source,String job) {
        Landmark { aliases=aliases==null?List.of():List.copyOf(aliases); }
    }
    record Point(String id,String dimension,List<Integer> feet,List<Integer> entrance,String region,Landmark landmark) {
        Point(String id,String dimension,List<Integer> feet,List<Integer> entrance,String region) {
            this(id,dimension,feet,entrance,region,null);
        }
        BlockPos pos() { return at(feet); }
        BlockPos portal() { return entrance==null?null:at(entrance); }
        String label() { return landmark==null?id:landmark.name(); }
        boolean named(String value) {
            return nameKey(id).equals(nameKey(value)) || nameKey(label()).equals(nameKey(value))
                    || landmark!=null && landmark.aliases().stream().anyMatch(alias->nameKey(alias).equals(nameKey(value)));
        }
    }
    record MarkContext(JsonObject messageScene,JsonObject arrived,String job,boolean agent) {}
    record Edge(String from,String to,String mode,int ticks,boolean verified) {}
    record Plan(List<Edge> edges,long ticks) {}
    private record State(String node,int pearls,int rockets) {}
    private record Visit(State state,long cost,List<Edge> path) {}
    record Location(String dimension,List<Integer> feet) {
        BlockPos pos() { return at(feet); }
    }
    record MineEntrance(Location exit,Location lastWorked) {}
    record Passage(Location from,Location to,String mode,int ticks,String job,List<List<Integer>> via) {}
    record Leg(String from,String to,String mode,int ticks,Location start,Location end,List<List<Integer>> via) {}
    record Trip(Point origin,Point destination,List<String> passed,String id,String status,String code,
                List<Leg> legs,Location actual,int pearlsRemaining,Integer rocketsRemaining) {
        Trip {
            if (status==null) status="complete";
            if (passed==null) passed=List.of();
            if (legs==null) legs=List.of();
        }
        Trip afterWorldReopen() {
            if (!status.equals("in_progress")) return this;
            return new Trip(origin,destination,passed,id,"interrupted","WORLD_REOPENED",legs,actual,pearlsRemaining,rocketsRemaining);
        }
    }
    private record Saved(Map<String,Point> points,List<Edge> edges,Trip lastTrip,
                         List<Trip> trips,List<Passage> passages,Map<String,List<List<Integer>>> portalStands,
                         List<MineEntrance> mineEntrances) {}
    private final Path file;
    private final Map<String,Point> points=new LinkedHashMap<>();
    private final List<Edge> edges=new ArrayList<>();
    private Trip lastTrip;
    private final ArrayList<Trip> trips=new ArrayList<>();
    private final ArrayList<Passage> passages=new ArrayList<>();
    private final Map<String,List<List<Integer>>> portalStands=new LinkedHashMap<>();
    private final List<MineEntrance> mineEntrances=new ArrayList<>();
    private boolean dirty;
    private int saveFailures,retryTicks;

    RouteBook(Path dir) {
        file=dir.resolve("routes-v1.json");
        if (Files.exists(file)) try {
            var saved=AICraft.JSON.fromJson(Files.readString(file),Saved.class);
            points.putAll(saved.points());
            edges.addAll(saved.edges());
            lastTrip=saved.lastTrip()==null?null:saved.lastTrip().afterWorldReopen();
            if (saved.trips()!=null) saved.trips().forEach(trip->trips.add(trip.afterWorldReopen()));
            else if (lastTrip!=null) trips.add(lastTrip);
            if (saved.passages()!=null) passages.addAll(saved.passages());
            if (saved.portalStands()!=null) portalStands.putAll(saved.portalStands());
            if (saved.mineEntrances()!=null) mineEntrances.addAll(saved.mineEntrances());
        } catch (IOException | RuntimeException e) { throw new IllegalStateException("ROUTE_BOOK_UNREADABLE",e); }
    }
    private static BlockPos at(List<Integer> p) { return new BlockPos(p.get(0),p.get(1),p.get(2)); }

    void rememberMine(Location exit,Location lastWorked) {
        if (!exit.dimension().equals(lastWorked.dimension())) return;
        var entry=new MineEntrance(exit,lastWorked);
        // Returning to the surface or beginning a new attempt must not erase the lower landing.
        for (var old:mineEntrances) if (old.exit().equals(exit)
                && old.lastWorked().pos().getY()<exit.pos().getY()-5
                && lastWorked.pos().getY()>=exit.pos().getY()-5) return;
        if (!mineEntrances.isEmpty() && mineEntrances.getLast().equals(entry)) return;
        mineEntrances.removeIf(old -> old.exit().equals(exit));
        mineEntrances.add(entry);
        while (mineEntrances.size()>24) mineEntrances.removeFirst();
        save();
    }

    List<BlockPos> mineWorkNear(net.minecraft.server.level.ServerPlayer actor) {
        var dimension=WorldAccess.dimension(actor.level());
        var feet=actor.blockPosition();
        return mineEntrances.reversed().stream()
                .filter(m->m.exit().dimension().equals(dimension) && m.lastWorked().dimension().equals(dimension))
                .filter(m->m.exit().pos().distSqr(feet)<=96*96 || m.lastWorked().pos().distSqr(feet)<=96*96)
                .map(m->m.lastWorked().pos()).filter(p->actor.level().getWorldBorder().isWithinBounds(p)
                        && !actor.level().isOutsideBuildHeight(p)).distinct().toList();
    }

    List<Location> mineEntrancesNear(net.minecraft.server.level.ServerPlayer actor) {
        var feet=actor.blockPosition();
        String dimension=WorldAccess.dimension(actor.level());
        return mineEntrances.reversed().stream().filter(mine -> mine.exit().dimension().equals(dimension)
                        && actor.level().getWorldBorder().isWithinBounds(mine.exit().pos())
                        && !actor.level().isOutsideBuildHeight(mine.exit().pos()))
                .filter(mine -> mine.lastWorked().pos().distSqr(feet)<=96*96 || mine.exit().pos().distSqr(feet)<=96*96)
                .sorted(Comparator.comparingDouble(mine -> Math.min(mine.lastWorked().pos().distSqr(feet),
                        mine.exit().pos().distSqr(feet))))
                .map(MineEntrance::exit).limit(4).toList();
    }
    private static String nameKey(String value) { return Normalizer.normalize(value.strip(),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }
    Point uniqueLandmark(String name) {
        var found=points.values().stream().filter(p->p.landmark()!=null && p.named(name)).limit(2).toList();
        return found.size()==1?found.getFirst():null;
    }
    Point resolve(String name) {
        if (points.containsKey(name)) return points.get(name);
        return points.values().stream().filter(point->point.named(name)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("UNKNOWN_ROUTE_POINT "+name));
    }
    PortalDiscovery discover(RobotBody body,Point goal) {
        return new PortalDiscovery(body.player(),goal,points.values());
    }
    Point point(String id) {
        var p=points.get(id);
        if(p==null) throw new IllegalArgumentException("UNKNOWN_ROUTE_POINT "+id);
        return p;
    }
    Point point(String id, PortalDiscovery discovery) {
        var known = points.get(id);
        if (known != null) return known;
        var predicted=discovery==null?null:discovery.points().get(id);
        if (predicted==null) throw new IllegalArgumentException("UNKNOWN_ROUTE_POINT "+id);
        return predicted;
    }
    void register(Tools tools) {
        tools.register("route.mark","登记有验证落脚点的地标。id 稳定，name 可用玩家原名，aliases 为名称数组。用 source=speaker|focus|body|arrival 选证据，或明确 pos（脚位）/anchor（对象方块）；job 引用本任务已验证的到达回执。改原地标位置需 replace=true。","id","name aliases pos anchor source job dimension region entrance replace",
                (body,args)->Work.immediate(()->mark(body,args,new MarkContext(null,null,null,false))));
        tools.register("route.alias","给已登记地标添加别名，沿用它的坐标和所有路线。","to alias","",
                (body,args)->Work.immediate(()->alias(resolve(Tools.string(args,"to",64)),Tools.string(args,"alias",64))));
        tools.register("route.link","登记一条有向交通连接，from/to 为地标，mode=walk|nether|end|gateway|gateway_pearl。穿门起点须登记 entrance；ticks 可填预计游戏刻。去程和回程分别登记。","from to mode","ticks",
                (body,args)->Work.immediate(()->link(args)));
        tools.register("route.list","分页查地标；query 匹配 ID、显示名、别名，dimension 可筛选维度。","", "query offset dimension",(body,args)->Work.immediate(()->list(args)));
        tools.register("route.plan","评估长途或跨维度路线，地标名传 to，坐标传 pos。比较步行、鞘翅、下界门、末地出入口和折跃门；maxPearls 默认0。","","to pos dimension maxPearls maxRockets",
                (body,args)->{
                    var target=destination(body,args);
                    int pearls=budget(body,args);
                    int rockets=FlightRockets.budget(body.player(),args);
                    return new Work() {
                        final PortalDiscovery probe=discover(body,target);
                        public Receipt tick() {
                            if (!probe.tick()) return null;
                            var plan=plan(body,target,pearls,Set.of(),null,false,probe,rockets);
                            probe.close();
                            return plan==null?Receipt.blocked("NO_KNOWN_CONNECTION"):Receipt.verified(plan);
                        }
                        public void cancel() { probe.close(); }
                    };
                });
        tools.register("route.go","执行长途或跨维度路线，地标名传 to，坐标传 pos。可沿已挖矿道撤出地表，核验下界门、末地出入口和折跃门的实际落点并续走，长途鞘翅自动选择落地接驳点。pos 可附 dimension，maxPearls 默认0。默认按需使用随身烟花，maxRockets 可限制整趟用量。","","to pos dimension maxPearls maxRockets",
                (body,args)->new RouteTravel(this,body,destination(body,args),budget(body,args))
                        .withRockets(FlightRockets.budget(body.player(),args)));
        tools.register("route.cross","穿过当前维度的下界门。pos 省略则在当前脚位周围自动找最近的已加载门；传 pos 时可给 dimension 验证入口维度。记录实测方向。","","pos dimension",
                (body,args)->{
                    String dimension=Tools.optionalId(args,"dimension");
                    var actual=WorldAccess.dimension(body.player().level());
                    if (dimension!=null && !dimension.equals(actual))
                        return Work.immediate(()->Work.Receipt.blocked("PORTAL_IN_OTHER_DIMENSION",Map.of("dimension",actual,"requested",dimension)));
                    return args.has("pos")?new PortalCrossing(body,Tools.position(args,"pos")):PortalCrossing.nearest(body);
                });
        tools.register("route.history","查询最近行程、已经走完的路段及普通移动记录。可传 trip 查指定行程。包含部分完成和中断。","","trip",
                (body,args)->Work.immediate(()->history(args)));
        tools.register("route.back","从当前脚位安全返回最近一次实走路线的起点。可给 trip 选指定行程。","","trip maxPearls maxRockets",
                (body,args)->continueTrip(body,args,true));
        tools.register("route.resume","从当前脚位重新规划到最近一次未完成行程的目的地。预算沿用行程剩余值，可传 trip。","","trip maxPearls maxRockets",
                (body,args)->continueTrip(body,args,false));
    }
    private Trip trip(JsonObject args) {
        if (!args.has("trip")) return lastTrip;
        var id=Tools.string(args,"trip",64);
        return trips.stream().filter(t->id.equals(t.id())).findFirst().orElse(null);
    }
    private Work.Receipt history(JsonObject args) {
        var selected=trip(args);
        if (args.has("trip") && selected==null) return Work.Receipt.blocked("UNKNOWN_TRIP");
        var report=new LinkedHashMap<String,Object>();
        if (selected!=null) {
            report.put("lastTrip",selected);
            report.put("origin",selected.origin());
            report.put("destination",selected.destination());
            report.put("passed",selected.passed());
        }
        report.put("trips",trips.reversed().stream().limit(4).map(t->Map.of("id",t.id()==null?"legacy":t.id(),
                "status",t.status(),"destination",t.destination(),"completedLegs",t.legs().size())).toList());
        report.put("recentPassages",passages.reversed().stream().limit(8).toList());
        return Work.Receipt.verified(report);
    }
    private Work continueTrip(RobotBody body,JsonObject args,boolean returning) {
        var selected=trip(args);
        if (!returning && !args.has("trip") && selected!=null && selected.status().equals("complete"))
            selected=trips.reversed().stream().filter(t->!t.status().equals("complete")).findFirst().orElse(null);
        if (selected==null || !returning && selected.status().equals("complete"))
            return noTrip(selected==null?"NO_RECORDED_TRIP":"TRIP_ALREADY_COMPLETE");
        int pearls=args.has("maxPearls")?budget(body,args):returning?0:selected.pearlsRemaining();
        var target=returning?selected.origin():selected.destination();
        int rockets=args.has("maxRockets") || returning ? FlightRockets.budget(body.player(),args)
                : selected.rocketsRemaining()==null?0:selected.rocketsRemaining();
        return new RouteTravel(this,body,points.getOrDefault(target.id(),target),pearls,returning?null:selected).withRockets(rockets);
    }
    private static Work noTrip(String reason) {
        return Work.immediate(()->Work.Receipt.blocked(reason));
    }
    Point destination(RobotBody body,JsonObject args) {
        if(args.has("to")==args.has("pos")) throw new IllegalArgumentException("SPECIFY_POINT_NAME_OR_POS");
        if(args.has("to")) {
            var known=resolve(Tools.string(args,"to",64));
            if(args.has("dimension") && !known.dimension().equals(Tools.optionalId(args,"dimension")))
                throw new IllegalArgumentException("NAMED_POINT_DIMENSION_MISMATCH");
            return known;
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
    Work.Receipt mark(RobotBody body,JsonObject args,MarkContext context) {
        String requested=Tools.string(args,"id",64);
        if (requested.startsWith("@")) throw new IllegalArgumentException("RESERVED_POINT_NAME");
        var actor=body.player();
        String source=args.has("source")?Tools.string(args,"source",12):
                args.has("job")?"arrival":args.has("pos") || args.has("anchor")?"coordinate":context.agent()?"":"body";
        if (source.isEmpty()) return Work.Receipt.blocked("LANDMARK_SOURCE_REQUIRED");
        JsonObject observed=switch(source) {
            case "body" -> Perception.snapshot(actor);
            case "speaker","focus" -> context.messageScene();
            case "arrival" -> context.arrived();
            case "coordinate" -> null;
            default -> throw new IllegalArgumentException("UNKNOWN_LANDMARK_SOURCE");
        };
        if (!source.equals("coordinate") && observed==null) return Work.Receipt.blocked("LANDMARK_SOURCE_UNAVAILABLE");
        var dim=observed==null?(args.has("dimension")?Tools.optionalId(args,"dimension"):WorldAccess.dimension(actor.level())):
                observed.get("dimension").getAsString();
        if (args.has("dimension") && !dim.equals(Tools.optionalId(args,"dimension")))
            return Work.Receipt.blocked("LANDMARK_DIMENSION_MISMATCH");
        var world=MachineFiles.level(actor.level().getServer(),dim);
        if (world==null) return Work.Receipt.blocked("LANDMARK_DIMENSION_UNAVAILABLE");
        BlockPos anchor=args.has("anchor")?Tools.position(args,"anchor"):
                source.equals("focus") && observed.has("focus")?Tools.position(observed,"focus"):null;
        if (source.equals("focus") && (anchor==null || !observed.has("focus")
                || !anchor.equals(Tools.position(observed,"focus")))) return Work.Receipt.blocked("LANDMARK_NO_OBSERVED_FOCUS");
        BlockPos feet;
        JsonObject support=null;
        if (observed!=null && !source.equals("focus")) {
            feet=Tools.position(observed,"feet");
            support=observed.getAsJsonObject("support");
            if (args.has("pos") && !feet.equals(Tools.position(args,"pos")))
                return Work.Receipt.blocked("LANDMARK_POSITION_EVIDENCE_MISMATCH");
            if (support==null && source.equals("speaker")) {
                feet=nearestStand(world,actor,feet);
                if (feet==null) return Work.Receipt.blocked("LANDMARK_NO_SAFE_FEET");
            } else if (support==null) return Work.Receipt.blocked("LANDMARK_NOT_GROUNDED");
        } else if (args.has("pos")) feet=Tools.position(args,"pos");
        else if (anchor!=null) feet=nearestStand(world,actor,anchor.above());
        else return Work.Receipt.blocked("LANDMARK_POSITION_REQUIRED");
        if (feet==null) return Work.Receipt.blocked("LANDMARK_NO_SAFE_FEET");
        if (anchor==null && source.equals("arrival")) anchor=Tools.position(support,"position");
        if (anchor!=null && feet.distSqr(anchor)>16) return Work.Receipt.blocked("LANDMARK_ANCHOR_TOO_FAR");
        var actual=WorldAccess.state(world,feet);
        if (support==null) {
            if (actual==null) return Work.Receipt.blocked("LANDMARK_UNLOADED");
            if (!PortalCrossing.safe(world,actor,feet))
                return Work.Receipt.blocked("LANDMARK_NO_SAFE_FEET",Map.of("dimension",dim,"feet",WorldAccess.coords(feet)));
            support=AICraft.JSON.toJsonTree(Map.of("position",WorldAccess.coords(feet.below()),
                    "block",WorldAccess.id(WorldAccess.state(world,feet.below())))).getAsJsonObject();
        } else {
            var supportState=WorldAccess.state(world,Tools.position(support,"position"));
            if (supportState!=null && !support.get("block").getAsString().equals(WorldAccess.id(supportState)))
                return Work.Receipt.blocked("LANDMARK_SUPPORT_CHANGED");
        }
        var anchorState=anchor==null?null:WorldAccess.state(world,anchor);
        String anchorBlock=anchorState==null?null:WorldAccess.id(anchorState);
        if (source.equals("focus") && (anchorState==null || anchorState.isAir()
                || observed.has("focusBlock") && !observed.get("focusBlock").getAsString().equals(anchorBlock)))
            return Work.Receipt.blocked("LANDMARK_ANCHOR_CHANGED");
        if (anchor!=null && anchorBlock==null && !(source.equals("arrival") && anchor.equals(Tools.position(support,"position"))))
            return Work.Receipt.blocked("LANDMARK_ANCHOR_UNLOADED");
        if (anchorState!=null && anchorState.isAir()) return Work.Receipt.blocked("LANDMARK_ANCHOR_IS_AIR");
        if (anchor!=null && anchorBlock==null) anchorBlock=support.get("block").getAsString();

        var previous=findName(requested);
        var entrance=args.has("entrance")?Tools.position(args,"entrance"):
                previous!=null && previous.dimension().equals(dim)?previous.portal():null;
        String id=previous==null?requested:previous.id();
        String name=args.has("name")?Tools.string(args,"name",64):previous==null?requested:previous.label();
        if (previous==null && entrance==null) {
            BlockPos checkedFeet=feet;
            BlockPos checkedAnchor=anchor;
            previous=points.values().stream().filter(point->point.portal()==null && point.dimension().equals(dim)
                    && point.pos().equals(checkedFeet) && (point.landmark()==null || point.landmark().anchor()==null
                    || checkedAnchor!=null && point.landmark().anchor().equals(WorldAccess.coords(checkedAnchor)))).findFirst().orElse(null);
            if (previous!=null) id=previous.id();
        }
        var aliases=new LinkedHashSet<String>();
        if (previous!=null && previous.landmark()!=null) aliases.addAll(previous.landmark().aliases());
        if (!nameKey(requested).equals(nameKey(id))) aliases.add(requested);
        if (previous!=null && !nameKey(previous.label()).equals(nameKey(name))) aliases.add(previous.label());
        if (args.has("aliases")) {
            if (!args.get("aliases").isJsonArray()) throw new IllegalArgumentException("EXPECTED_LANDMARK_ALIASES");
            for (var value:args.getAsJsonArray("aliases")) {
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank()
                        || value.getAsString().length()>64) throw new IllegalArgumentException("INVALID_LANDMARK_ALIAS");
                aliases.add(value.getAsString().strip());
            }
        }
        var conflict=nameConflict(id,name,aliases);
        if (conflict!=null) return Work.Receipt.blocked("LANDMARK_NAME_CONFLICT",view(conflict));
        if (aliases.size()>24) return Work.Receipt.blocked("LANDMARK_ALIAS_LIMIT");
        boolean moved=previous!=null && (!previous.dimension().equals(dim) || !previous.pos().equals(feet)
                || !Objects.equals(previous.portal(),entrance));
        if (moved && (!args.has("replace") || !Tools.bool(args,"replace")))
            return Work.Receipt.blocked("ROUTE_POINT_EXISTS",view(previous));
        String region=args.has("region")?Tools.string(args,"region",48):previous==null?"":previous.region();
        if (anchor==null && previous!=null && !moved && previous.landmark()!=null) {
            var old=previous.landmark();
            anchorBlock=old.anchorBlock();
            var metadata=new Landmark(name,List.copyOf(aliases),old.anchor(),anchorBlock,
                    WorldAccess.coords(Tools.position(support,"position")),support.get("block").getAsString(),source,context.job());
            return saveMark(previous,dim,feet,entrance,region,metadata,false);
        }
        var metadata=new Landmark(name,List.copyOf(aliases),anchor==null?null:WorldAccess.coords(anchor),anchorBlock,
                WorldAccess.coords(Tools.position(support,"position")),support.get("block").getAsString(),source,context.job());
        return saveMark(id,dim,feet,entrance,region,metadata,moved);
    }

    private Work.Receipt saveMark(Point previous,String dim,BlockPos feet,BlockPos entrance,String region,
                                  Landmark metadata,boolean moved) {
        return saveMark(previous.id(),dim,feet,entrance,region,metadata,moved);
    }
    private Work.Receipt saveMark(String id,String dim,BlockPos feet,BlockPos entrance,String region,
                                  Landmark metadata,boolean moved) {
        var point=new Point(id,dim,WorldAccess.coords(feet),entrance==null?null:WorldAccess.coords(entrance),region,metadata);
        points.put(id,point);
        if (moved) edges.replaceAll(e->e.from().equals(id)||e.to().equals(id)?new Edge(e.from(),e.to(),e.mode(),e.ticks(),false):e);
        learnRecentWalks();
        save();
        return Work.Receipt.verified(view(point));
    }

    static BlockPos nearestStand(ServerLevel world,net.minecraft.server.level.ServerPlayer actor,BlockPos desired) {
        if (PortalCrossing.safe(world,actor,desired)) return desired;
        BlockPos best=null;
        double cost=Double.POSITIVE_INFINITY;
        for (var pos:BlockPos.betweenClosed(desired.offset(-2,-3,-2),desired.offset(2,1,2))) {
            double score=pos.distSqr(desired)+(pos.getY()>desired.getY()?3:0);
            if (score<cost && PortalCrossing.safe(world,actor,pos)) { best=pos.immutable(); cost=score; }
        }
        return best;
    }

    private Point findName(String value) {
        return points.values().stream().filter(point->point.named(value)).findFirst().orElse(null);
    }
    private Point nameConflict(String id,String name,Collection<String> aliases) {
        for (var point:points.values())
            if (!point.id().equals(id) && (point.named(name) || aliases.stream().anyMatch(point::named))) return point;
        return null;
    }
    private Work.Receipt alias(Point point,String alias) {
        if (point.named(alias)) return Work.Receipt.verified(view(point));
        var conflict=nameConflict(point.id(),point.label(),List.of(alias));
        if (conflict!=null) return Work.Receipt.blocked("LANDMARK_NAME_CONFLICT",view(conflict));
        var old=point.landmark();
        var aliases=new ArrayList<String>(old==null?List.of():old.aliases());
        if (aliases.size()>=24) return Work.Receipt.blocked("LANDMARK_ALIAS_LIMIT");
        aliases.add(alias);
        var metadata=old==null?new Landmark(point.label(),aliases,null,null,null,null,"legacy",null):
                new Landmark(old.name(),aliases,old.anchor(),old.anchorBlock(),old.support(),old.supportBlock(),old.source(),old.job());
        return saveMark(point,point.dimension(),point.pos(),point.portal(),point.region(),metadata,false);
    }

    private Map<String,Object> view(Point point) {
        var data=new LinkedHashMap<String,Object>();
        data.put("id",point.id());
        data.put("name",point.label());
        data.put("dimension",point.dimension());
        data.put("feet",point.feet());
        if (point.entrance()!=null) data.put("entrance",point.entrance());
        if (portalStands.containsKey(point.id())) data.put("portalStands",portalStands.get(point.id()));
        data.put("region",point.region());
        var mark=point.landmark();
        data.put("aliases",mark==null?List.of():mark.aliases());
        if (mark!=null) {
            if (mark.anchor()!=null) data.put("anchor",mark.anchor());
            if (mark.anchorBlock()!=null) data.put("anchorBlock",mark.anchorBlock());
            if (mark.support()!=null) data.put("support",mark.support());
            if (mark.supportBlock()!=null) data.put("supportBlock",mark.supportBlock());
            if (mark.job()!=null) data.put("sourceJob",mark.job());
            data.put("source",mark.source());
        }
        return data;
    }
    private Work.Receipt list(JsonObject args) {
        String q=args.has("query")?Tools.string(args,"query",64).toLowerCase(Locale.ROOT):"";
        int offset=args.has("offset")?Tools.integer(args.get("offset"),"offset",0,1_000_000):0;
        String dimension=Tools.optionalId(args,"dimension");
        var rows=landmarks(q,dimension).stream().skip(offset).limit(17).toList();
        return Work.Receipt.verified(Map.of("points",rows.stream().limit(16).toList(),"nextOffset",rows.size()>16?offset+16:-1));
    }
    List<Map<String,Object>> landmarks(String query,String dimension) {
        String q=nameKey(query);
        return points.values().stream().filter(p->dimension==null || p.dimension().equals(dimension))
                .filter(p->nameKey(p.label()).contains(q) || nameKey(p.id()).contains(q) ||
                        p.landmark()!=null && p.landmark().aliases().stream().anyMatch(a->nameKey(a).contains(q)))
                .map(this::view).toList();
    }
    private Work.Receipt link(JsonObject args) {
        var from=resolve(Tools.string(args,"from",64));
        var to=resolve(Tools.string(args,"to",64));
        String mode=Tools.string(args,"mode",20);
        boolean same=from.dimension().equals(to.dimension());
        boolean valid=switch(mode) {
            case "walk" -> same;
            case "nether" -> !same && Set.of(from.dimension(),to.dimension()).equals(Set.of("minecraft:overworld","minecraft:the_nether"));
            case "end" -> !same && (from.dimension().equals("minecraft:the_end") || to.dimension().equals("minecraft:the_end"));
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
        if (points.containsKey(edge.from()) && points.containsKey(edge.to()) && !edge.mode().equals("elytra"))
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
        if (!departure.mode().equals("nether")) {
            boolean pearl=departure.mode().equals("gateway_pearl");
            var stand=EndPortals.stand(departure.world(),body.player(),departure.entry(),pearl);
            if (stand!=null) {
                var from=endpoint(departure.world(),departure.entry(),stand);
                var to=EndPortals.arrival(WorldAccess.dimension(arrival.world()),arrival.feet());
                points.putIfAbsent(to.id(),to);
                edges.removeIf(e->e.from().equals(from.id()) && e.mode().equals(departure.mode()) && !e.to().equals(to.id()));
                replace(new Edge(from.id(),to.id(),departure.mode(),60,true));
                data.put("from",from.id());
                data.put("to",to.id());
            }
            return data;
        }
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

    void rememberTrip(Trip trip) {
        if (trip.legs().isEmpty() && "in_progress".equals(trip.status())) return;
        trips.removeIf(old->Objects.equals(trip.id(),old.id()));
        trips.add(trip);
        if (trips.size()>24) trips.removeFirst();
        lastTrip=trip;
        save();
    }

    static Location location(net.minecraft.server.level.ServerPlayer actor) {
        return new Location(WorldAccess.dimension(actor.level()),WorldAccess.coords(actor.blockPosition()));
    }

    void observedMovement(Passage passage) {
        if (passage.from().equals(passage.to())) return;
        passages.add(passage);
        if (passages.size()>48) passages.removeFirst();
        learnWalk(passage);
        save();
    }
    private void learnRecentWalks() {
        for (var passage:passages) learnWalk(passage);
    }
    private boolean learnWalk(Passage passage) {
        if (!passage.mode().equals("walk") || !passage.from().dimension().equals(passage.to().dimension())
                || passage.from().pos().distSqr(passage.to().pos())<9) return false;
        var from=nearestPoint(passage.from());
        var to=nearestPoint(passage.to());
        if (from==null || to==null || from.id().equals(to.id())) return false;
        var edge=new Edge(from.id(),to.id(),"walk",Math.max(1,passage.ticks()),true);
        var previous=edges.stream().filter(e->e.from().equals(edge.from()) && e.to().equals(edge.to())
                && e.mode().equals("walk")).findFirst().orElse(null);
        if (previous!=null && previous.verified()) return false;
        if (previous!=null) edges.remove(previous);
        edges.add(edge);
        return true;
    }
    private Point nearestPoint(Location location) {
        Point closest=null;
        double distance=10;
        for (var point:points.values()) {
            if (!point.dimension().equals(location.dimension()) || Math.abs(point.pos().getY()-location.pos().getY())>1) continue;
            double candidate=point.pos().distSqr(location.pos());
            if (candidate>9 || candidate>distance) continue;
            closest=candidate==distance?null:point;
            distance=candidate;
        }
        return closest;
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
        var stand=WorldAccess.coords(body.player().blockPosition());
        var entries=new ArrayList<>(portalStands.getOrDefault(point.id(),List.of()));
        if (!entries.contains(stand)) {
            if (entries.size()==6) entries.removeFirst();
            entries.add(stand);
            portalStands.put(point.id(),List.copyOf(entries));
        }
        if (point.id().startsWith("@portal/") && !PortalCrossing.safe(body.player(),point.pos()))
            points.put(point.id(),new Point(point.id(),point.dimension(),stand,point.entrance(),point.region(),point.landmark()));
        learnRecentWalks();
        save();
    }
    BlockPos rememberedPortalStand(Point point,net.minecraft.server.level.ServerPlayer actor) {
        return portalStands.getOrDefault(point.id(),List.of()).stream().map(RouteBook::at)
                .filter(pos->PortalCrossing.safe(actor,pos))
                .min(Comparator.comparingDouble(pos->pos.distSqr(actor.blockPosition()))).orElse(null);
    }
    void verifiedLegacyFeet(Point point,net.minecraft.server.level.ServerPlayer actor) {
        if (point.id().startsWith("@") || point.portal()!=null || point.landmark()!=null && point.landmark().support()!=null
                || !point.dimension().equals(WorldAccess.dimension(actor.level())) || !actor.onGround()) return;
        var feet=actor.blockPosition();
        if (feet.getX()!=point.pos().getX() || feet.getZ()!=point.pos().getZ() || Math.abs(feet.getY()-point.pos().getY())>2
                || !PortalCrossing.safe(actor,feet)) return;
        var support=WorldAccess.state(actor.level(),feet.below());
        if (support==null) return;
        var old=point.landmark();
        var migrated=new Landmark(point.label(),old==null?List.of():old.aliases(),null,null,WorldAccess.coords(feet.below()),
                WorldAccess.id(support),"verified_arrival",null);
        if (!point.pos().equals(feet)) edges.replaceAll(e->e.from().equals(point.id())||e.to().equals(point.id())
                ? new Edge(e.from(),e.to(),e.mode(),e.ticks(),false):e);
        points.put(point.id(),new Point(point.id(),point.dimension(),WorldAccess.coords(feet),null,point.region(),migrated));
        save();
    }
    void outletChanged(Edge edge) {
        if(edge.verified()) replace(new Edge(edge.from(),edge.to(),edge.mode(),edge.ticks(),false));
    }
    void missingNetherPortal(String point) {
        if (edges.removeIf(edge -> edge.mode().equals("nether") && (edge.from().equals(point) || edge.to().equals(point)))) save();
    }
    private void replace(Edge edge) {
        edges.removeIf(e->e.from().equals(edge.from()) && e.to().equals(edge.to()) && e.mode().equals(edge.mode()));
        edges.add(edge);
        save();
    }
    private static int walkTicks(BlockPos a,BlockPos b) { return Math.max(1,(int)(Math.sqrt(a.distSqr(b))*5+Math.abs(a.getY()-b.getY())*3)); }
    Plan transferPlan(RobotBody body,Point target,Set<Edge> excluded,Point arrived) {
        return plan(body,target,0,excluded,arrived,true,null,0);
    }
    Plan plan(RobotBody body,Point target,int pearls,Set<Edge> excluded,Point arrived,boolean transfer,
              PortalDiscovery discovery,int rocketBudget) {
        var actor=body.player();
        String dim=WorldAccess.dimension(actor.level());
        BlockPos feet=actor.blockPosition();
        int rockets=rocketBudget<=0?0:Math.min(rocketBudget,FlightRockets.stock(actor).availableTotal());
        var queue=new PriorityQueue<>(Comparator.comparingLong(Visit::cost));
        var best=new HashMap<State,Long>();
        var labels=new HashMap<String,List<State>>();
        var outgoing=new HashMap<String,List<Edge>>();
        for(var e:edges) {
            // The End exit follows this player's current spawn, including changes since the last trip.
            if (e.mode().equals("end") && points.get(e.from())!=null
                    && points.get(e.from()).dimension().equals("minecraft:the_end")) {
                var spawn=actor.getRespawnConfig()==null?actor.level().getRespawnData():actor.getRespawnConfig().respawnData();
                var old=points.get(e.to());
                if (old==null || !old.dimension().equals(spawn.dimension().identifier().toString())
                        || old.pos().distSqr(spawn.pos())>36) continue;
            }
            outgoing.computeIfAbsent(e.from(),k->new ArrayList<>()).add(e);
        }
        var nodes = new LinkedHashMap<>(points);
        if (discovery != null) {
            discovery.points().forEach(nodes::putIfAbsent);
            for (var edge : discovery.edges()) {
                var local = outgoing.computeIfAbsent(edge.from(), ignored -> new ArrayList<>());
                if (local.stream().noneMatch(known -> known.mode().equals(edge.mode()) && known.verified())) local.add(edge);
            }
        }
        boolean canFly = !transfer && rockets > 0 && body.flightGear().available(body,8);
        // Expand only stations reached by the queue. Multiple fuel/pearl labels share the same adjacency.
        var expanded=new HashSet<String>();
        var exits=new HashMap<String,List<Point>>();
        for (var group:outgoing.entrySet()) {
            var station=nodes.get(group.getKey());
            if (station==null || station.portal()==null) continue;
            for (var e:group.getValue()) {
                var exit=nodes.get(e.to());
                if (exit!=null && !e.mode().equals("walk") && exit.dimension().equals(target.dimension())
                        && exit.pos().distSqr(target.pos())<=224*224) {
                    exits.computeIfAbsent(station.dimension(),ignored->new ArrayList<>()).add(station);
                    break;
                }
            }
        }
        for(var p:nodes.values()) {
            if(!p.id().equals(target.id()) && p.dimension().equals(target.dimension()) && p.pos().distSqr(target.pos())<=224*224
                    && Math.abs(p.pos().getY()-target.pos().getY())<=20
                    && outgoing.getOrDefault(p.id(),List.of()).stream().noneMatch(e->e.to().equals(target.id())&&e.mode().equals("walk")))
                outgoing.computeIfAbsent(p.id(),k->new ArrayList<>()).add(
                        new Edge(p.id(),target.id(),"walk",walkTicks(p.pos(),target.pos()),false));
            if (canFly && p.dimension().equals(target.dimension()) && (p.portal()!=null || p.id().startsWith("@arrival/")))
                addFlight(outgoing.computeIfAbsent(p.id(),ignored->new ArrayList<>()),p.id(),p.pos(),target,rockets);
        }
        var nearby=nodes.values().stream().filter(p->p.dimension().equals(dim) && p.pos().distSqr(feet)<=224*224
                && Math.abs(p.pos().getY()-feet.getY())<=20 && !p.id().equals(target.id()))
                .sorted(Comparator.comparingDouble(p->p.pos().distSqr(feet))).limit(16).toList();
        var entry=new ArrayList<Edge>();
        for(var p:nearby) entry.add(new Edge("@here",p.id(),"walk",walkTicks(feet,p.pos()),false));
        nodes.values().stream().filter(p->p.portal()!=null && p.dimension().equals(dim)
                && Math.abs(p.pos().getY()-feet.getY())<=20 && p.pos().distSqr(feet)<=224*224 && !nearby.contains(p))
                .sorted(Comparator.comparingDouble(p->p.pos().distSqr(feet))).limit(8)
                .forEach(p->entry.add(new Edge("@here",p.id(),"walk",walkTicks(feet,p.pos()),false)));
        if (canFly) {
            nodes.values().stream().filter(p->p.portal()!=null && p.dimension().equals(dim) && !p.id().equals(target.id()))
                    .sorted(Comparator.comparingDouble(p->p.pos().distSqr(feet))).limit(24)
                    .forEach(p->addFlight(entry,"@here",feet,p,rockets));
        }
        if(dim.equals(target.dimension())) {
            if (!transfer || feet.distSqr(target.pos())<=224*224)
                entry.add(new Edge("@here",target.id(),"walk",walkTicks(feet,target.pos()),false));
            if (canFly) addFlight(entry,"@here",feet,target,rockets);
        }
        if (canFly) connectExits(entry,"@here",feet,exits.get(dim),rockets);
        outgoing.put("@here",entry);
        var start=new State(arrived!=null?arrived.id():"@here",0,0);
        best.put(start,0L); queue.add(new Visit(start,0,List.of()));
        while(!queue.isEmpty()) {
            var v=queue.remove();
            if(v.cost()!=best.getOrDefault(v.state(),Long.MAX_VALUE)) continue;
            if(v.state().node().equals(target.id())) return new Plan(v.path(),v.cost());
            var station=nodes.get(v.state().node());
            if (station!=null && (station.portal()!=null || station.id().startsWith("@arrival/"))
                    && expanded.add(station.id())) {
                connectStation(station,nodes,outgoing,canFly,rockets,discovery!=null,exits);
            }
            for(var e:outgoing.getOrDefault(v.state().node(),List.of())) {
                if (transfer && !e.mode().equals("walk") && !e.mode().equals("nether")) continue;
                if(excluded.stream().anyMatch(x->x.from().equals(e.from())&&x.to().equals(e.to())&&x.mode().equals(e.mode()))) continue;
                int used=v.state().pearls()+(e.mode().equals("gateway_pearl")?1:0);
                if(used>pearls) continue;
                int fuel=v.state().rockets();
                int expectedFuel=0;
                if (e.mode().equals("elytra")) {
                    var from=e.from().equals("@here")?feet:nodes.get(e.from()).pos();
                    var to=e.to().equals(target.id())?target.pos():nodes.get(e.to()).pos();
                    double distance=Math.sqrt(from.distSqr(to));
                    int reserve=SegmentedElytra.reserve(distance,to.getY()-from.getY());
                    expectedFuel=SegmentedElytra.expected(distance,to.getY()-from.getY());
                    if (reserve>rockets-fuel) continue;
                    fuel+=reserve;
                }
                // A positive-cost loop cannot add fuel, pearls, or another reachable station.
                if (e.to().equals(start.node()) || v.path().stream().anyMatch(step->step.to().equals(e.to()))) continue;
                var next=new State(e.to(),used,fuel);
                long cooldown=e.mode().equals("nether")?Math.max(0L,actor.getPortalCooldown()-v.cost()):0;
                // Prefer the cheaper flight for close alternatives without spending emergency reserves.
                long cost=v.cost()+cooldown+e.ticks()+10L*expectedFuel+(e.verified()?0:e.mode().equals("walk")?90:180);
                // All costs are positive. Only keep non-dominated time/fuel/pearl labels at each station.
                var at=labels.computeIfAbsent(next.node(),ignored->new ArrayList<>());
                if (at.stream().anyMatch(s->s.pearls()<=next.pearls() && s.rockets()<=next.rockets()
                        && best.get(s)<=cost)) continue;
                at.removeIf(s->{
                    if (s.pearls()<next.pearls() || s.rockets()<next.rockets() || best.get(s)<cost) return false;
                    best.remove(s);
                    return true;
                });
                at.add(next);
                best.put(next,cost);
                var path=new ArrayList<>(v.path()); path.add(e);
                queue.add(new Visit(next,cost,List.copyOf(path)));
            }
        }
        return null;
    }
    private static void connectStation(Point station,Map<String,Point> nodes,Map<String,List<Edge>> outgoing,
                                       boolean canFly,int rockets,boolean discovering,Map<String,List<Point>> exits) {
        var local=outgoing.computeIfAbsent(station.id(),ignored->new ArrayList<>());
        if (canFly) {
            nodes.values().stream().filter(p->p.portal()!=null && !p.id().equals(station.id())
                    && p.dimension().equals(station.dimension()))
                    .sorted(Comparator.comparingDouble(p->p.pos().distSqr(station.pos()))).limit(24)
                    .forEach(p->addFlight(local,station.id(),station.pos(),p,rockets));
        }
        int range = station.id().startsWith("@arrival/") ? 224 : discovering && station.dimension().equals("minecraft:the_nether") ? 512 : 96;
        nodes.values().stream().filter(next->next.portal()!=null && !station.id().equals(next.id())
                        && station.dimension().equals(next.dimension()) && station.pos().distSqr(next.pos())<=range*range
                        && Math.abs(station.pos().getY()-next.pos().getY())<=(station.id().startsWith("@arrival/")?96:24))
                .sorted(Comparator.comparingDouble(next->station.pos().distSqr(next.pos()))).limit(12)
                .filter(next->local.stream().noneMatch(edge->edge.to().equals(next.id()) && edge.mode().equals("walk")))
                .forEach(next->local.add(new Edge(station.id(),next.id(),"walk",walkTicks(station.pos(),next.pos()),false)));
        // Dense hubs can fill every nearest-neighbour slot. Keep the destination-side doors in contention.
        if (canFly) connectExits(local,station.id(),station.pos(),exits.get(station.dimension()),rockets);
    }

    private static void connectExits(List<Edge> choices,String from,BlockPos pos,List<Point> exits,int rockets) {
        if (exits==null) return;
        exits.stream().filter(p->!p.id().equals(from))
                .sorted(Comparator.comparingDouble(p->pos.distSqr(p.pos()))).limit(8)
                .filter(p->choices.stream().noneMatch(e->e.mode().equals("elytra") && e.to().equals(p.id())))
                .forEach(p->addFlight(choices,from,pos,p,rockets));
    }

    private static void addFlight(List<Edge> choices,String from,BlockPos feet,Point target,int rockets) {
        double distance=Math.sqrt(feet.distSqr(target.pos()));
        if (distance>=96 && rockets>=SegmentedElytra.reserve(distance,target.pos().getY()-feet.getY()))
            choices.add(new Edge(from,target.id(),"elytra",120+(int)(distance/1.25),false));
    }
    private void save() {
        dirty=true;
        if(retryTicks==0) writeSnapshot();
    }

    void retrySave() {
        if(dirty && (retryTicks==0 || --retryTicks==0)) writeSnapshot();
    }

    void flushSave() {
        if(dirty) writeSnapshot();
    }

    private void writeSnapshot() {
        Path temp=null;
        try {
            temp=Files.createTempFile(file.getParent(),"routes-v1-",".pending");
            Files.writeString(temp,AICraft.JSON.toJson(new Saved(points,edges,lastTrip,trips,passages,portalStands,mineEntrances)));
            try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
            dirty=false;saveFailures=retryTicks=0;
        } catch(IOException e) {
            if(temp!=null)try{Files.deleteIfExists(temp);}catch(IOException cleanup){e.addSuppressed(cleanup);}
            retryTicks=Math.min(200,5 << Math.min(saveFailures++,6));
            AICraft.LOG.warn("event=route_save_failed file={} retryTicks={}",file,retryTicks,e);
        }
    }
}
