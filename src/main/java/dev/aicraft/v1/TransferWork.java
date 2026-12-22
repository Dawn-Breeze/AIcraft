package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/** A trip reserves multiple cargo slots, including across restarts. Each coupled slot update has a persistent intent. */
final class TransferWork implements Work {
    static final String TOOL = "inventory.transfer";
    static final int MAX_AMOUNT = 100_000;
    private static final Set<String> DIMENSIONS=Set.of("minecraft:overworld","minecraft:the_nether","minecraft:the_end");
    private enum Step { TAKE, PUT, RETURN }

    static String pauseMessage(String code) {
        return switch (code) {
            case "TRANSFER_SOURCE_EMPTY" -> "来源缺货";
            case "TRANSFER_DESTINATION_FULL" -> "目的箱已满";
            case "TRANSFER_RETURN_FULL" -> "来源箱无空间接回多余货物";
            case "TRANSFER_BACKPACK_FULL" -> "机器人主背包没有空槽";
            case "TRANSFER_STORAGE_CHANGED" -> "原容器已被更换或拆分";
            case "TRANSFER_SAVED_SLOT_CHANGED" -> "存档里的容器槽位与搬运记录不一致";
            case "TRANSFER_CARGO_CHANGED" -> "在途背包槽已变动";
            case "TRANSFER_WRITE_UNCERTAIN" -> "两端槽位与未结算的搬运记录不一致";
            case "TRANSFER_UNREACHABLE" -> "无法走到容器旁";
            case "TRANSFER_NO_ROUTE" -> "未找到可用路线，请先登记或走通附近的下界门";
            case "TRANSFER_END_TRANSIT_UNSUPPORTED" -> "末地暂只支持同维度搬运";
            case "TRANSFER_SAME_STORAGE" -> "来源和目的地指向同一个容器";
            case "TRANSFER_STORAGE_UNSUPPORTED", "NOT_A_CONTAINER" -> "所选位置没有可搬运的箱子或木桶";
            case "TARGET_UNLOADED", "DOUBLE_CHEST_INCOMPLETE" -> "容器所在区块尚未完整加载";
            case "UNOPENED_LOOT" -> "容器的战利品还未生成，请先打开";
            default -> code;
        };
    }

    record Endpoint(String dimension,BlockPos pos) {
        List<Integer> coordinates() { return WorldAccess.coords(pos); }
        RouteBook.Point routeTarget() { return new RouteBook.Point("@destination",dimension,coordinates(),null,""); }
    }

    static boolean traversable(String from,String to) {
        return from.equals(to) || (!from.equals("minecraft:the_end") && !to.equals("minecraft:the_end"));
    }

    static String dimension(JsonObject args,String key,String fallback) {
        String value=args.has(key) ? Tools.optionalId(args,key) : fallback;
        if (value==null || !DIMENSIONS.contains(value)) throw new IllegalArgumentException("TRANSFER_UNKNOWN_DIMENSION");
        return value;
    }

    record Spec(List<Integer> from, List<Integer> to, String dimension, String toDimension, String item, JsonObject components,
                boolean finishGoal) {
        Spec { if (toDimension==null) toDimension=dimension; }

        static Spec read(JsonObject args, String currentDimension, boolean manual) {
            var from = Tools.position(args, "from");
            var to = Tools.position(args, "to");
            var sourceDimension=TransferWork.dimension(args,"fromDimension",currentDimension);
            var destinationDimension=TransferWork.dimension(args,"toDimension",currentDimension);
            if (!traversable(currentDimension,sourceDimension) || !traversable(sourceDimension,destinationDimension))
                throw new IllegalArgumentException(pauseMessage("TRANSFER_END_TRANSIT_UNSUPPORTED"));
            if (sourceDimension.equals(destinationDimension) && from.equals(to)) throw new IllegalArgumentException("TRANSFER_SAME_STORAGE");
            var item = Tools.optionalId(args, "item");
            if (item != null && (!BuiltInRegistries.ITEM.containsKey(Identifier.parse(item)) || item.equals("minecraft:air")))
                throw new IllegalArgumentException("TRANSFER_UNKNOWN_ITEM");
            var components = Tools.components(args);
            if (item == null && (components == null || components.isEmpty()))
                throw new IllegalArgumentException("TRANSFER_ITEM_OR_COMPONENTS_REQUIRED");
            boolean finishGoal = args.has("finishGoal") && Tools.bool(args, "finishGoal");
            return new Spec(WorldAccess.coords(from),WorldAccess.coords(to),sourceDimension,destinationDimension,item,components,manual || finishGoal);
        }

        BlockPos position(boolean source) {
            var coords = source ? from : to;
            return new BlockPos(coords.get(0), coords.get(1), coords.get(2));
        }
        Endpoint endpoint(boolean source) { return new Endpoint(source ? dimension : toDimension,position(source)); }
        boolean crossesDimensions() { return !dimension.equals(toDimension); }
    }

    private record Image(String item, int count, String fingerprint) {}
    private record Intent(Step step, int storageSlot, int packSlot, int amount,
                          Image storageBefore, Image storageAfter, Image packBefore, Image packAfter) {
        boolean source() { return step != Step.PUT; }
    }
    private record Destination(List<Integer> position, String dimension, List<String> identity, Map<Integer,Image> slots, int delivered) {
        Endpoint endpoint(String fallback) { return new Endpoint(dimension==null ? fallback : dimension,blockPosition(position)); }
    }
    record Delivery(List<Integer> position,String dimension,int delivered) {}

    static final class State {
        Spec spec;
        String session;
        String job;
        int amount;
        int delivered;
        int writes;
        int revision = 1;
        int carrySlot = -1;
        Image carry;
        // carry remains the head so older saved single-stack jobs load unchanged.
        final Map<Integer,Image> extraCargo = new LinkedHashMap<>();
        boolean loading;
        Intent pending;
        List<String> sourceId;
        List<String> destinationId;
        final Map<Integer,Image> sourceSlots = new LinkedHashMap<>();
        final Map<Integer,Image> destinationSlots = new LinkedHashMap<>();
        final List<Destination> previousDestinations = new ArrayList<>();
        List<Integer> requestedDestination;
        String requestedDestinationDimension;
        boolean destinationCheckRequired;

        private State() {} // Keep defaults when loading a transfer saved before destination revisions.

        State(Spec spec, int amount, String session, String job) {
            this.spec = spec;
            this.amount = amount;
            this.session = session;
            this.job = job;
        }

        List<String> identity(boolean source) { return source ? sourceId : destinationId; }
        Map<Integer,Image> slots(boolean source) { return source ? sourceSlots : destinationSlots; }
        boolean canRelease(String reason) {
            return !spec.finishGoal() && carry==null && extraCargo.isEmpty() && pending==null
                    && requestedDestination==null && !destinationCheckRequired
                    && (Set.of("TRANSFER_DESTINATION_FULL","TRANSFER_SOURCE_EMPTY","TRANSFER_BACKPACK_FULL").contains(reason)
                        || delivered==0 && writes==0 && sourceSlots.isEmpty() && destinationSlots.isEmpty()
                        && previousDestinations.isEmpty() && Set.of("NOT_A_CONTAINER","TRANSFER_STORAGE_UNSUPPORTED").contains(reason));
        }
        int inTransit() { return carry == null ? 0 : carry.count()+extraCargo.values().stream().mapToInt(Image::count).sum(); }

        private int deliveredHere() {
            return delivered - previousDestinations.stream().mapToInt(Destination::delivered).sum();
        }

        Endpoint requestedEndpoint() {
            return requestedDestination==null ? null : new Endpoint(requestedDestinationDimension==null ? spec.dimension() : requestedDestinationDimension,
                    blockPosition(requestedDestination));
        }

        void requestDestination(Endpoint destination) {
            if (destination.equals(spec.endpoint(true))) throw new IllegalArgumentException(pauseMessage("TRANSFER_SAME_STORAGE"));
            var selected=requestedDestination==null ? spec.endpoint(false) : requestedEndpoint();
            if (!destination.equals(selected)) revision++;
            boolean same=destination.equals(spec.endpoint(false));
            requestedDestination=same ? null : destination.coordinates();
            requestedDestinationDimension=same ? null : destination.dimension();
        }

        void acceptDestination(Endpoint endpoint,ContainerWork.Storage target) {
            requestedDestination=null;
            requestedDestinationDimension=null;
            if (spec.toDimension().equals(endpoint.dimension()) && target.blocks().contains(spec.position(false))) return;
            var coordinates=endpoint.coordinates();
            var previous=previousDestinations.stream().filter(entry -> {
                var prior=entry.endpoint(spec.dimension());
                return prior.dimension().equals(endpoint.dimension()) && target.blocks().contains(prior.pos());
            }).findFirst().orElse(null);
            int deliveredHere=deliveredHere();
            if (previous!=null) previousDestinations.remove(previous);
            if (destinationId!=null) previousDestinations.add(new Destination(spec.to(),spec.toDimension(),destinationId,
                    Map.copyOf(destinationSlots),deliveredHere));
            spec=new Spec(spec.from(),previous==null ? coordinates : previous.position(),
                    spec.dimension(),endpoint.dimension(),spec.item(),spec.components(),spec.finishGoal());
            destinationId=previous==null ? null : previous.identity();
            destinationSlots.clear();
            if (previous!=null) destinationSlots.putAll(previous.slots());
            destinationCheckRequired=!destinationSlots.isEmpty();
        }

        List<Delivery> deliveries() {
            var deliveries=new ArrayList<Delivery>();
            for (var destination:previousDestinations) {
                if (destination.delivered()>0) deliveries.add(new Delivery(destination.position(),destination.endpoint(spec.dimension()).dimension(),destination.delivered()));
            }
            int here=deliveredHere();
            if (here>0) deliveries.add(new Delivery(spec.to(),spec.toDimension(),here));
            return deliveries;
        }

        Map<String,Object> summary() {
            var data = new LinkedHashMap<String,Object>();
            data.put("job", job);
            data.put("from", spec.from());
            data.put("to", spec.to());
            data.put("dimension", spec.dimension());
            data.put("fromDimension",spec.dimension());
            data.put("toDimension",spec.toDimension());
            if (spec.item() != null) data.put("item", spec.item());
            if (spec.components() != null) data.put("components", spec.components());
            data.put("amount", amount);
            data.put("delivered", delivered);
            data.put("inTransit", inTransit());
            data.put("remaining", amount - delivered);
            data.put("writes", writes);
            data.put("revision", revision);
            data.put("deliveries",deliveries());
            if (requestedDestination!=null) {
                data.put("requestedDestination",requestedDestination);
                data.put("requestedDestinationDimension",requestedEndpoint().dimension());
            }
            if (carry != null) {data.put("carrySlot", carrySlot);data.put("cargoSlots",1+extraCargo.size());}
            if (pending != null) {
                data.put("pending", pending.step().name());
                data.put("pendingDimension",spec.endpoint(pending.source()).dimension());
            }
            return data;
        }
    }

    private final RobotBody body;
    private final RouteBook routes;
    private final State state;
    private final String session;
    private final Consumer<State> save;
    private final int initialDelivered,initialWrites;
    private boolean checkedSource;
    private boolean checkedDestination;
    private boolean checkedCargo;
    private int checkedPreviousDestinations;
    private Navigation navigation;
    private RouteTravel route;
    private Endpoint navigationTarget;
    private boolean routeCheckedForLoad;

    TransferWork(RobotBody body, RouteBook routes, State state, String session, Consumer<State> save) {
        this.body = body;
        this.routes = routes;
        this.state = state;
        initialDelivered=state.delivered;initialWrites=state.writes;
        this.session = session;
        this.save = save;
    }

    @Override public Receipt tick() {
        var actor = body.player();
        for(boolean source:new boolean[]{true,false}){
            var ep=state.spec.endpoint(source);
            var level=MachineFiles.level(actor.level().getServer(),ep.dimension());
            if(level!=null&&!MachineAccess.permitted(level,ep.pos(),source?"take":"put"))
                return blocked("MACHINE_ZONE_FORBIDDEN",location(ep));
        }
        if (state.pending!=null) {
            boolean source=state.pending.source();
            if (source ? !checkedSource : !checkedDestination) return checkStorage(actor,source);
            return recoverIntent(actor);
        }
        if (!checkedCargo) {
            var error = cargoError(actor);
            if (error != null) return error;
            checkedCargo = true;
        }
        if (!session.equals(state.session) && checkedPreviousDestinations<state.previousDestinations.size())
            return checkPreviousDestination(actor);
        if(state.requestedDestination!=null) return redirect(actor);
        boolean reopened=!session.equals(state.session);
        int remaining=state.amount-state.delivered;
        if (!checkedSource && (!state.spec.crossesDimensions() || state.carry==null || state.inTransit()>remaining
                || reopened && !state.sourceSlots.isEmpty())) return checkStorage(actor,true);
        if (state.loading && state.carry!=null && state.inTransit()<remaining && canInteract(actor,state.spec.endpoint(true))) return take(actor,remaining-state.inTransit());
        if (!checkedDestination && (state.carry!=null && state.inTransit()<=remaining || reopened && !state.destinationSlots.isEmpty()
                || !state.spec.crossesDimensions() && atDimension(actor,state.spec.endpoint(false))
                && actor.level().isLoaded(state.spec.position(false)))) return checkStorage(actor,false);
        if (reopened) {
            state.session = session;
            save.accept(state);
        }
        if (remaining == 0 && state.carry == null) return Receipt.verified(progress());
        if (state.carry == null) return take(actor, remaining);
        return put(actor, state.inTransit() > remaining, remaining);
    }

    private Receipt redirect(ServerPlayer actor) {
        if (state.delivered==state.amount) {
            state.requestedDestination=null;
            state.requestedDestinationDimension=null;
            save.accept(state);
            return null;
        }
        var endpoint=state.requestedEndpoint();
        var destLevel=MachineFiles.level(actor.level().getServer(),endpoint.dimension());
        if(destLevel!=null&&!MachineAccess.permitted(destLevel,endpoint.pos(),"put"))return blocked("MACHINE_ZONE_FORBIDDEN",location(endpoint));
        if (!canInspect(actor,endpoint)) return approach(actor,endpoint);
        var pos=endpoint.pos();
        var target=ContainerWork.storage(actor,pos);
        if (waitingForChunk(target)) {
            var result=approach(actor,endpoint);
            if (result!=null || !actor.isWithinBlockInteractionRange(pos,0)) return result;
            target=ContainerWork.storage(actor,pos);
        }
        if (target.error()!=null) return blocked(target.error(),location(endpoint));
        if (state.spec.dimension().equals(endpoint.dimension()) && target.blocks().contains(state.spec.position(true)))
            return blocked("TRANSFER_SAME_STORAGE",location(endpoint));
        state.acceptDestination(endpoint,target);
        checkedDestination=false;
        checkedPreviousDestinations=0;
        routeCheckedForLoad=false;
        cancel();
        save.accept(state);
        return null;
    }

    private static BlockPos blockPosition(List<Integer> coords) {
        return new BlockPos(coords.get(0),coords.get(1),coords.get(2));
    }

    private static boolean waitingForChunk(ContainerWork.Storage target) {
        return "TARGET_UNLOADED".equals(target.error()) || "DOUBLE_CHEST_INCOMPLETE".equals(target.error());
    }

    private Receipt checkStorage(ServerPlayer actor, boolean source) {
        var endpoint=state.spec.endpoint(source);
        var pos=endpoint.pos();
        var expected=state.identity(source);
        var target=inspect(actor,endpoint,expected!=null);
        if (target==null) return approach(actor,endpoint);
        if (waitingForChunk(target)) {
            var result = approach(actor, endpoint);
            if (result != null) return result;
            if (!actor.isWithinBlockInteractionRange(pos, 0)) return null;
            target = ContainerWork.storage(actor, pos);
        }
        var error = storageError(target, source);
        if (error != null) return error;
        if (expected != null && !expected.equals(target.identity(false))) return blocked("TRANSFER_STORAGE_CHANGED",location(endpoint));
        if (!session.equals(state.session) || !source && state.destinationCheckRequired) {
            int pendingSlot=state.pending!=null && state.pending.source()==source ? state.pending.storageSlot() : -1;
            var mismatch=checkSavedSlots(actor,endpoint,target,state.slots(source),pendingSlot);
            if (mismatch!=null) return mismatch;
        }
        if (expected == null) {
            if (!state.spec.crossesDimensions() && target.blocks().contains(state.spec.position(!source))) return blocked("TRANSFER_SAME_STORAGE");
            var identity = target.identity(true);
            if (source) state.sourceId = identity;
            else state.destinationId = identity;
            save.accept(state);
        }
        if (source) checkedSource = true;
        else {
            checkedDestination = true;
            if (state.destinationCheckRequired) {
                state.destinationCheckRequired=false;
                save.accept(state);
            }
        }
        return null;
    }

    private Receipt checkPreviousDestination(ServerPlayer actor) {
        var previous=state.previousDestinations.get(checkedPreviousDestinations);
        if (!previous.slots().isEmpty()) {
            var endpoint=previous.endpoint(state.spec.dimension());
            var pos=endpoint.pos();
            var target=inspect(actor,endpoint,true);
            if (target==null) return approach(actor,endpoint);
            if (waitingForChunk(target)) {
                var result=approach(actor,endpoint);
                if (result!=null || !actor.isWithinBlockInteractionRange(pos,0)) return result;
                target=ContainerWork.storage(actor,pos);
            }
            if (target.error()!=null) {
                String code="NOT_A_CONTAINER".equals(target.error()) ? "TRANSFER_STORAGE_CHANGED" : target.error();
                return blocked(code,location(endpoint));
            }
            if (!previous.identity().equals(target.identity(false)))
                return blocked("TRANSFER_STORAGE_CHANGED",location(endpoint));
            var mismatch=checkSavedSlots(actor,endpoint,target,previous.slots(),-1);
            if (mismatch!=null) return mismatch;
        }
        checkedPreviousDestinations++;
        return null;
    }

    private static Map<String,Object> location(Endpoint endpoint) {
        return Map.of("position",endpoint.coordinates(),"targetDimension",endpoint.dimension());
    }

    private Receipt checkSavedSlots(ServerPlayer actor,Endpoint endpoint,ContainerWork.Storage target,Map<Integer,Image> saved,int pendingSlot) {
        for (var entry:saved.entrySet()) {
            if (entry.getKey()==pendingSlot) continue;
            var found=image(actor,target.container().getItem(entry.getKey()));
            if (!entry.getValue().equals(found)) return blocked("TRANSFER_SAVED_SLOT_CHANGED",Map.of("position",endpoint.coordinates(),
                    "targetDimension",endpoint.dimension(),"slot",entry.getKey(),"found",found,"expected",entry.getValue()));
        }
        return null;
    }

    private Receipt take(ServerPlayer actor, int remaining) {
        var endpoint=state.spec.endpoint(true);
        var pos=endpoint.pos();
        if (!canInteract(actor,endpoint)) return approach(actor,endpoint);
        cancel();
        if (!routeCheckedForLoad && state.spec.crossesDimensions()) {
            var destination=state.spec.endpoint(false);
            if (routes.transferPlan(body,destination.routeTarget(),Set.of(),null)==null)
                return blocked("TRANSFER_NO_ROUTE",location(destination));
            routeCheckedForLoad=true;
        }
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, true);
        if (error != null) return error;
        var check=cargoError(actor);
        if(check!=null)return check;
        var pack = actor.getInventory();
        int packSlot = -1;
        for (int slot = 9; slot < 36; slot++) {
            if (pack.getItem(slot).isEmpty()) { packSlot = slot; break; }
        }
        var sink=state.spec.endpoint(false);
        if(atDimension(actor,sink)&&actor.level().isLoaded(sink.pos())){
            var dest=ContainerWork.storage(actor,sink.pos());
            var invalid=state.destinationId==null?storageError(dest,false):boundStorageError(dest,false);
            if(invalid!=null)return invalid;
        }
        if (packSlot < 0) return finishLoad("TRANSFER_BACKPACK_FULL");
        var storage = target.container();boolean found=false;
        for (int slot = 0; slot < storage.getContainerSize(); slot++) {
            var stack = storage.getItem(slot);
            if (stack.isEmpty() || PortableStorage.reserved(stack) || state.spec.item() != null && !state.spec.item().equals(WorldAccess.item(stack))
                    || !ItemFacts.matches(actor.level(), stack, state.spec.components())) continue;
            int amount = Math.min(remaining, Math.min(stack.getCount(), stack.getMaxStackSize()));
            if(!MachineAccess.accepts(actor.level(),pos,stack,false))continue;
            var dest=state.spec.endpoint(false);
            var level=MachineFiles.level(actor.level().getServer(),dest.dimension());
            if(level!=null&&!MachineAccess.accepts(level,dest.pos(),stack,true))return finishLoad("MACHINE_ZONE_FORBIDDEN");
            found=true;int available=room(actor,stack);
            if(available<=0)continue;
            amount=Math.min(amount,available);
            return write(actor, target, Step.TAKE, slot, packSlot, amount);
        }
        return finishLoad(found?"TRANSFER_DESTINATION_FULL":"TRANSFER_SOURCE_EMPTY");
    }

    // Simulate existing cargo before reserving another slot at a loaded destination.
    private int room(ServerPlayer actor,ItemStack candidate){
        var endpoint=state.spec.endpoint(false);
        if(!atDimension(actor,endpoint)||!actor.level().isLoaded(endpoint.pos()))return Integer.MAX_VALUE;
        var target=ContainerWork.storage(actor,endpoint.pos());
        if(target.error()!=null)return 0;
        var dst=target.container();
        var slots=new ItemStack[dst.getContainerSize()];
        for(int i=0;i<slots.length;i++)slots[i]=dst.getItem(i).copy();
        var reserved=new ArrayList<>(state.extraCargo.keySet());
        if(state.carry!=null)reserved.addFirst(state.carrySlot);
        reserved.add(-1);
        for(int index:reserved){
            var stack=index<0?candidate:actor.getInventory().getItem(index);
            int left=stack.getCount();
            for(int j=0;j<slots.length&&left>0;j++){
                var s=slots[j];
                if(!dst.canPlaceItem(j,stack)||!s.isEmpty()&&!ItemStack.isSameItemSameComponents(s,stack))continue;
                int n=Math.min(left,Math.min(stack.getMaxStackSize(),dst.getMaxStackSize(stack))-s.getCount());
                if(n>0){slots[j]=stack.copyWithCount(s.getCount()+n);left-=n;}
            }
            if(index<0)return stack.getCount()-left;
            if(left>0)return 0;
        }
        return 0;
    }

    private Receipt finishLoad(String code) {
        if (state.carry==null) return blocked(code);
        state.loading=false;
        save.accept(state);
        return null;
    }

    private Receipt put(ServerPlayer actor, boolean returning, int remaining) {
        var endpoint=state.spec.endpoint(returning);
        var pos=endpoint.pos();
        if (!canInteract(actor,endpoint)) return approach(actor,endpoint);
        cancel();
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, returning);
        if (error != null) return error;
        error = cargoError(actor);
        if (error != null) return error;
        var carried = actor.getInventory().getItem(state.carrySlot);
        if(!returning&&!MachineAccess.accepts(actor.level(),pos,carried,true))return blocked("MACHINE_ZONE_FORBIDDEN");
        int amount = Math.min(carried.getCount(),returning ? state.inTransit() - remaining : state.inTransit());
        var storage = target.container();
        for (int slot = 0; slot < storage.getContainerSize(); slot++) {
            int capacity = capacity(storage, slot, carried);
            if (capacity > 0) return write(actor, target, returning ? Step.RETURN : Step.PUT, slot, state.carrySlot, Math.min(amount, capacity));
        }
        return blocked(returning ? "TRANSFER_RETURN_FULL" : "TRANSFER_DESTINATION_FULL");
    }

    private static int capacity(Container storage, int slot, ItemStack stack) {
        var present = storage.getItem(slot);
        if (!storage.canPlaceItem(slot, stack) || !present.isEmpty() && !ItemStack.isSameItemSameComponents(present, stack)) return 0;
        return Math.min(stack.getMaxStackSize(), storage.getMaxStackSize(stack)) - present.getCount();
    }

    private static boolean atDimension(ServerPlayer actor,Endpoint endpoint) {
        return WorldAccess.dimension(actor.level()).equals(endpoint.dimension());
    }

    private boolean canInspect(ServerPlayer actor,Endpoint endpoint) { return route==null && atDimension(actor,endpoint); }

    private ContainerWork.Storage inspect(ServerPlayer actor,Endpoint endpoint,boolean bound) {
        if (route!=null) return null;
        if (atDimension(actor,endpoint)) return ContainerWork.storage(actor,endpoint.pos());
        if (!bound) return null;
        // A loaded remote container can confirm a saved image without a round trip.
        var level=MachineFiles.level(actor.level().getServer(),endpoint.dimension());
        if (level==null) return null;
        var target=ContainerWork.storage(level,endpoint.pos());
        return waitingForChunk(target) ? null : target;
    }

    private boolean canInteract(ServerPlayer actor,Endpoint endpoint) {
        return canInspect(actor,endpoint) && MachineAccess.close(actor,endpoint.pos());
    }

    private Receipt approach(ServerPlayer actor, Endpoint endpoint) {
        var pos=endpoint.pos();
        boolean local=atDimension(actor,endpoint);
        if (canInteract(actor,endpoint)) { cancel(); return null; }
        if (!local && !traversable(WorldAccess.dimension(actor.level()),endpoint.dimension()))
            return blocked("TRANSFER_END_TRANSIT_UNSUPPORTED",location(endpoint));
        if (!endpoint.equals(navigationTarget)) {
            cancel();
            if (!local || actor.blockPosition().distSqr(pos)>48*48) {
                var goal=endpoint.routeTarget();
                var plan=routes.transferPlan(body,goal,Set.of(),null);
                if (plan!=null && !plan.edges().isEmpty()) route=RouteTravel.toContainer(routes,body,goal,plan);
                else if (!local) return blocked("TRANSFER_NO_ROUTE",location(endpoint));
            }
            if (route==null) navigation=MachineAccess.approach(body,pos);
            navigationTarget=endpoint;
        }
        var receipt=route==null ? navigation.tick() : route.tick();
        if (receipt == null) return null;
        cancel();
        if (receipt.state().equals("verified") && canInteract(body.player(),endpoint)) return null;
        return blocked("TRANSFER_UNREACHABLE",Map.of("position",endpoint.coordinates(),"targetDimension",endpoint.dimension(),"route",receipt.evidence()));
    }

    private Receipt storageError(ContainerWork.Storage target, boolean source) {
        if (target.error() == null) return null;
        String code = target.error();
        if (state.identity(source) != null && "NOT_A_CONTAINER".equals(code)) code = "TRANSFER_STORAGE_CHANGED";
        return blocked(code,location(state.spec.endpoint(source)));
    }

    private Receipt boundStorageError(ContainerWork.Storage target, boolean source) {
        var error = storageError(target, source);
        if (error != null) return error;
        return state.identity(source).equals(target.identity(false)) ? null : blocked("TRANSFER_STORAGE_CHANGED",location(state.spec.endpoint(source)));
    }

    private Receipt cargoError(ServerPlayer actor) {
        if (state.carry == null) return null;
        for(var slot:state.extraCargo.entrySet()){
            if(!slot.getValue().equals(image(actor,actor.getInventory().getItem(slot.getKey()))))
                return blocked("TRANSFER_CARGO_CHANGED",Map.of("slot",slot.getKey()));
        }
        var found = image(actor, actor.getInventory().getItem(state.carrySlot));
        return state.carry.equals(found) ? null : blocked("TRANSFER_CARGO_CHANGED", Map.of("found", found, "expected", state.carry));
    }

    private Receipt write(ServerPlayer actor, ContainerWork.Storage target, Step step, int slot, int packSlot, int amount) {
        var pack = actor.getInventory();
        var storage = target.container();
        boolean taking = step == Step.TAKE;
        var stored = storage.getItem(slot);
        var packed = pack.getItem(packSlot);
        var transfer = ContainerWork.prepareTransfer(taking ? stored : packed, taking ? packed : stored, amount);
        var intent = new Intent(step, slot, packSlot, amount, image(actor, stored),
                image(actor, taking ? transfer.fromAfter() : transfer.toAfter()), image(actor, packed),
                image(actor, taking ? transfer.toAfter() : transfer.fromAfter()));
        state.pending = intent;
        save.accept(state);
        ContainerWork.applyTransfer(pack, storage, !taking, taking ? slot : packSlot, taking, taking ? packSlot : slot, transfer);
        return reconcile(actor, target, intent, false);
    }

    private Receipt recoverIntent(ServerPlayer actor) {
        var intent = state.pending;
        var endpoint=state.spec.endpoint(intent.source());
        var pos=endpoint.pos();
        if (!canInteract(actor,endpoint)) return approach(actor,endpoint);
        cancel();
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, intent.source());
        return error == null ? reconcile(actor, target, intent, true) : error;
    }

    private Receipt reconcile(ServerPlayer actor, ContainerWork.Storage target, Intent intent, boolean recovery) {
        var stored = image(actor, target.container().getItem(intent.storageSlot()));
        var packed = image(actor, actor.getInventory().getItem(intent.packSlot()));
        if (stored.equals(intent.storageAfter()) && packed.equals(intent.packAfter())) {
            state.slots(intent.source()).put(intent.storageSlot(), stored);
            state.loading=intent.step()==Step.TAKE;
            if(state.loading&&state.carry!=null){
                state.extraCargo.put(intent.packSlot(),packed);
            } else if(packed.count()>0){
                state.carrySlot=intent.packSlot();
                state.carry=packed;
            } else if(!state.extraCargo.isEmpty()){
                state.carrySlot=state.extraCargo.keySet().iterator().next();
                state.carry=state.extraCargo.remove(state.carrySlot);
            } else {
                state.carrySlot=-1;
                state.carry=null;
            }
            if (intent.step() == Step.PUT) state.delivered += intent.amount();
            state.writes++;
        } else if (!recovery || !stored.equals(intent.storageBefore()) || !packed.equals(intent.packBefore())) {
            var endpoint=state.spec.endpoint(intent.source());
            return blocked("TRANSFER_WRITE_UNCERTAIN",Map.of("position",endpoint.coordinates(),"targetDimension",endpoint.dimension(),
                    "storageSlot",intent.storageSlot(),"packSlot",intent.packSlot(),"storage",stored,"backpack",packed));
        } else {
            state.slots(intent.source()).put(intent.storageSlot(), stored);
        }
        state.pending = null;
        save.accept(state);
        return null;
    }

    private Receipt blocked(String code) { return blocked(code, Map.of()); }

    private Receipt blocked(String code, Map<String,Object> details) {
        var evidence = balance();
        evidence.putAll(details);
        return state.delivered == 0 && state.carry == null && state.pending == null
                ? Receipt.blocked(code, evidence) : Receipt.partial(code, evidence);
    }

    private static Image image(ServerPlayer actor, ItemStack stack) {
        if (stack.isEmpty()) return new Image("minecraft:air", 0, "");
        var ops = RegistryOps.create(JsonOps.INSTANCE, actor.level().registryAccess());
        var encoded = ItemStack.CODEC.encodeStart(ops, stack).getOrThrow();
        try {
            var bytes = canonical(encoded).toString().getBytes(StandardCharsets.UTF_8);
            return new Image(WorldAccess.item(stack), stack.getCount(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static JsonElement canonical(JsonElement value) {
        if (value.isJsonObject()) {
            var sorted = new JsonObject();
            value.getAsJsonObject().keySet().stream().sorted().forEach(key -> sorted.add(key, canonical(value.getAsJsonObject().get(key))));
            return sorted;
        }
        if (value.isJsonArray()) {
            var ordered = new com.google.gson.JsonArray();
            value.getAsJsonArray().forEach(element -> ordered.add(canonical(element)));
            return ordered;
        }
        return value;
    }

    private Map<String,Object> balance(){
        var evidence=state.summary();
        evidence.put("deliveredDelta",state.delivered-initialDelivered);
        evidence.put("writesDelta",state.writes-initialWrites);
        return evidence;
    }
    @Override public Object progress() { return balance(); }
    @Override public boolean allowsTransit(String dimension) { return route!=null && route.allowsTransit(dimension); }
    @Override public boolean yieldForDefense() { return route!=null ? route.yieldForDefense() : navigation==null || navigation.yieldForDefense(); }
    @Override public void cancel() {
        if (route!=null) route.cancel();
        route=null;
        if (navigation != null) navigation.cancel();
        navigation = null;
        navigationTarget = null;
    }
}
