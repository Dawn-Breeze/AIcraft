package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/** One batch uses one empty backpack slot. Each coupled slot update has a persistent intent. */
final class TransferWork implements Work {
    static final String TOOL = "inventory.transfer";
    static final int MAX_AMOUNT = 100_000;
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
            case "TRANSFER_WRONG_DIMENSION" -> "机器人目前不在搬运所在维度";
            case "TRANSFER_SAME_STORAGE" -> "来源和目的地指向同一个容器";
            case "TRANSFER_STORAGE_UNSUPPORTED", "NOT_A_CONTAINER" -> "所选位置没有可搬运的箱子或木桶";
            case "TARGET_UNLOADED", "DOUBLE_CHEST_INCOMPLETE" -> "容器所在区块尚未完整加载";
            case "UNOPENED_LOOT" -> "容器的战利品还未生成，请先打开";
            default -> code;
        };
    }

    record Spec(List<Integer> from, List<Integer> to, String dimension, String item, JsonObject components,
                boolean finishGoal) {
        static Spec read(JsonObject args, String dimension, boolean manual) {
            var from = Tools.position(args, "from");
            var to = Tools.position(args, "to");
            if (from.equals(to)) throw new IllegalArgumentException("TRANSFER_SAME_STORAGE");
            var item = Tools.optionalId(args, "item");
            if (item != null && (!BuiltInRegistries.ITEM.containsKey(Identifier.parse(item)) || item.equals("minecraft:air")))
                throw new IllegalArgumentException("TRANSFER_UNKNOWN_ITEM");
            var components = Tools.components(args);
            if (item == null && (components == null || components.isEmpty()))
                throw new IllegalArgumentException("TRANSFER_ITEM_OR_COMPONENTS_REQUIRED");
            boolean finishGoal = args.has("finishGoal") && Tools.bool(args, "finishGoal");
            return new Spec(WorldAccess.coords(from), WorldAccess.coords(to), dimension, item, components, manual || finishGoal);
        }

        BlockPos position(boolean source) {
            var coords = source ? from : to;
            return new BlockPos(coords.get(0), coords.get(1), coords.get(2));
        }
    }

    private record Image(String item, int count, String fingerprint) {}
    private record Intent(Step step, int storageSlot, int packSlot, int amount,
                          Image storageBefore, Image storageAfter, Image packBefore, Image packAfter) {
        boolean source() { return step != Step.PUT; }
    }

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
        Intent pending;
        List<String> sourceId;
        List<String> destinationId;
        final Map<Integer,Image> sourceSlots = new LinkedHashMap<>();
        final Map<Integer,Image> destinationSlots = new LinkedHashMap<>();

        State(Spec spec, int amount, String session, String job) {
            this.spec = spec;
            this.amount = amount;
            this.session = session;
            this.job = job;
        }

        List<String> identity(boolean source) { return source ? sourceId : destinationId; }
        Map<Integer,Image> slots(boolean source) { return source ? sourceSlots : destinationSlots; }
        int inTransit() { return carry == null ? 0 : carry.count(); }

        Map<String,Object> summary() {
            var data = new LinkedHashMap<String,Object>();
            data.put("job", job);
            data.put("from", spec.from());
            data.put("to", spec.to());
            data.put("dimension", spec.dimension());
            if (spec.item() != null) data.put("item", spec.item());
            if (spec.components() != null) data.put("components", spec.components());
            data.put("amount", amount);
            data.put("delivered", delivered);
            data.put("inTransit", inTransit());
            data.put("remaining", amount - delivered);
            data.put("writes", writes);
            data.put("revision", revision);
            if (carry != null) data.put("carrySlot", carrySlot);
            if (pending != null) data.put("pending", pending.step().name());
            return data;
        }
    }

    private final RobotBody body;
    private final State state;
    private final String session;
    private final Consumer<State> save;
    private boolean checkedSource;
    private boolean checkedDestination;
    private boolean checkedCargo;
    private Navigation navigation;
    private BlockPos navigationTarget;

    TransferWork(RobotBody body, State state, String session, Consumer<State> save) {
        this.body = body;
        this.state = state;
        this.session = session;
        this.save = save;
    }

    @Override public Receipt tick() {
        var actor = body.player();
        if (!state.spec.dimension().equals(WorldAccess.dimension(actor.level()))) return blocked("TRANSFER_WRONG_DIMENSION");
        if (!checkedCargo && state.pending == null) {
            var error = cargoError(actor);
            if (error != null) return error;
            checkedCargo = true;
        }
        if (!checkedSource) return checkStorage(actor, true);
        if (!checkedDestination) return checkStorage(actor, false);
        if (state.pending != null) return recoverIntent(actor);
        if (!session.equals(state.session)) {
            state.session = session;
            save.accept(state);
        }
        int remaining = state.amount - state.delivered;
        if (remaining == 0 && state.carry == null) return Receipt.verified(progress());
        if (state.carry == null) return take(actor, remaining);
        return put(actor, state.inTransit() > remaining, remaining);
    }

    private Receipt checkStorage(ServerPlayer actor, boolean source) {
        var pos = state.spec.position(source);
        var target = ContainerWork.storage(actor, pos);
        if ("TARGET_UNLOADED".equals(target.error()) || "DOUBLE_CHEST_INCOMPLETE".equals(target.error())) {
            var result = approach(actor, pos);
            if (result != null) return result;
            if (!actor.isWithinBlockInteractionRange(pos, 0)) return null;
            target = ContainerWork.storage(actor, pos);
        }
        var error = storageError(target, source);
        if (error != null) return error;
        var expected = state.identity(source);
        if (expected != null && !expected.equals(target.identity(false))) return blocked("TRANSFER_STORAGE_CHANGED", Map.of("position", WorldAccess.coords(pos)));
        if (!session.equals(state.session)) {
            for (var entry : state.slots(source).entrySet()) {
                if (state.pending != null && state.pending.source() == source && state.pending.storageSlot() == entry.getKey()) continue;
                var found = image(actor, target.container().getItem(entry.getKey()));
                if (!entry.getValue().equals(found)) return blocked("TRANSFER_SAVED_SLOT_CHANGED",
                        Map.of("position", WorldAccess.coords(pos), "slot", entry.getKey(), "found", found, "expected", entry.getValue()));
            }
        }
        if (expected == null) {
            if (target.blocks().contains(state.spec.position(!source))) return blocked("TRANSFER_SAME_STORAGE");
            var identity = target.identity(true);
            if (source) state.sourceId = identity;
            else state.destinationId = identity;
            save.accept(state);
        }
        if (source) checkedSource = true;
        else checkedDestination = true;
        return null;
    }

    private Receipt take(ServerPlayer actor, int remaining) {
        var pos = state.spec.position(true);
        if (!actor.isWithinBlockInteractionRange(pos, 0)) return approach(actor, pos);
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, true);
        if (error != null) return error;
        var pack = actor.getInventory();
        int packSlot = -1;
        for (int slot = 9; slot < 36; slot++) {
            if (pack.getItem(slot).isEmpty()) { packSlot = slot; break; }
        }
        if (packSlot < 0) return blocked("TRANSFER_BACKPACK_FULL");
        var storage = target.container();
        for (int slot = 0; slot < storage.getContainerSize(); slot++) {
            var stack = storage.getItem(slot);
            if (stack.isEmpty() || PortableStorage.reserved(stack) || state.spec.item() != null && !state.spec.item().equals(WorldAccess.item(stack))
                    || !ItemFacts.matches(actor.level(), stack, state.spec.components())) continue;
            int amount = Math.min(remaining, Math.min(stack.getCount(), stack.getMaxStackSize()));
            return write(actor, target, Step.TAKE, slot, packSlot, amount);
        }
        return blocked("TRANSFER_SOURCE_EMPTY");
    }

    private Receipt put(ServerPlayer actor, boolean returning, int remaining) {
        var pos = state.spec.position(returning);
        if (!actor.isWithinBlockInteractionRange(pos, 0)) return approach(actor, pos);
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, returning);
        if (error != null) return error;
        error = cargoError(actor);
        if (error != null) return error;
        var carried = actor.getInventory().getItem(state.carrySlot);
        int amount = returning ? state.inTransit() - remaining : state.inTransit();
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

    private Receipt approach(ServerPlayer actor, BlockPos pos) {
        if (actor.isWithinBlockInteractionRange(pos, 0)) return null;
        if (!pos.equals(navigationTarget)) {
            cancel();
            navigation = new Navigation(body, pos, Navigation.Mode.TOUCH, null);
            navigationTarget = pos;
        }
        var receipt = navigation.tick();
        if (receipt == null) return null;
        cancel();
        if (receipt.state().equals("verified") && actor.isWithinBlockInteractionRange(pos, 0)) return null;
        return blocked("TRANSFER_UNREACHABLE", Map.of("position", WorldAccess.coords(pos), "navigation", receipt.code()));
    }

    private Receipt storageError(ContainerWork.Storage target, boolean source) {
        if (target.error() == null) return null;
        String code = target.error();
        if (state.identity(source) != null && "NOT_A_CONTAINER".equals(code)) code = "TRANSFER_STORAGE_CHANGED";
        return blocked(code, Map.of("position", WorldAccess.coords(state.spec.position(source))));
    }

    private Receipt boundStorageError(ContainerWork.Storage target, boolean source) {
        var error = storageError(target, source);
        if (error != null) return error;
        return state.identity(source).equals(target.identity(false)) ? null : blocked("TRANSFER_STORAGE_CHANGED",
                Map.of("position", WorldAccess.coords(state.spec.position(source))));
    }

    private Receipt cargoError(ServerPlayer actor) {
        if (state.carry == null) return null;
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
        var pos = state.spec.position(intent.source());
        if (!actor.isWithinBlockInteractionRange(pos, 0)) return approach(actor, pos);
        var target = ContainerWork.storage(actor, pos);
        var error = boundStorageError(target, intent.source());
        return error == null ? reconcile(actor, target, intent, true) : error;
    }

    private Receipt reconcile(ServerPlayer actor, ContainerWork.Storage target, Intent intent, boolean recovery) {
        var stored = image(actor, target.container().getItem(intent.storageSlot()));
        var packed = image(actor, actor.getInventory().getItem(intent.packSlot()));
        if (stored.equals(intent.storageAfter()) && packed.equals(intent.packAfter())) {
            state.slots(intent.source()).put(intent.storageSlot(), stored);
            state.carrySlot = packed.count() == 0 ? -1 : intent.packSlot();
            state.carry = packed.count() == 0 ? null : packed;
            if (intent.step() == Step.PUT) state.delivered += intent.amount();
            state.writes++;
        } else if (!recovery || !stored.equals(intent.storageBefore()) || !packed.equals(intent.packBefore())) {
            return blocked("TRANSFER_WRITE_UNCERTAIN", Map.of("position", WorldAccess.coords(state.spec.position(intent.source())),
                    "storageSlot", intent.storageSlot(), "packSlot", intent.packSlot(), "storage", stored, "backpack", packed));
        } else {
            state.slots(intent.source()).put(intent.storageSlot(), stored);
        }
        state.pending = null;
        save.accept(state);
        return null;
    }

    private Receipt blocked(String code) { return blocked(code, Map.of()); }

    private Receipt blocked(String code, Map<String,Object> details) {
        var evidence = state.summary();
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

    @Override public Object progress() { return state.summary(); }
    @Override public boolean yieldForDefense() { return navigation == null || navigation.yieldForDefense(); }
    @Override public void cancel() {
        if (navigation != null) navigation.cancel();
        navigation = null;
        navigationTarget = null;
    }
}
