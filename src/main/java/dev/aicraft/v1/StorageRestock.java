package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

/** A bounded top-up. Each load occupies a known empty backpack slot until deposited. */
final class StorageRestock implements Work {
    private final RobotBody body;
    private final ServerLevel world;
    private final BlockPos source, destination;
    private final String item;
    private final JsonObject filter;
    private final int target;
    private BlockEntity sourceIdentity, destinationIdentity;
    private int delivered, carried, observed = -1, packSlot;
    private ItemStack cargo = ItemStack.EMPTY;
    private Navigation navigation;

    StorageRestock(RobotBody body, JsonObject args) {
        this.body = body;
        world = body.player().level();
        source = Tools.position(args, "source");
        destination = Tools.position(args, "destination");
        if (source.equals(destination)) throw new IllegalArgumentException("SAME_STORAGE");
        item = SurvivalSkills.item(args);
        filter = Tools.components(args);
        target = Tools.integer(args.get("target"), "target", 1, 3456);
    }

    private BlockEntity storage(BlockPos pos) {
        if(!MachineAccess.permitted(world,pos,pos.equals(source)?"take":"put"))return null;
        var state = WorldAccess.state(world, pos);
        if (state == null) return null;
        var entity = world.getBlockEntity(pos);
        if (entity instanceof RandomizableContainerBlockEntity loot && loot.getLootTable() != null) return null;
        if (entity instanceof BarrelBlockEntity || entity instanceof ShulkerBoxBlockEntity) return entity;
        if (entity instanceof ChestBlockEntity && state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return entity;
        return null;
    }

    @Override public Receipt tick() {
        if (body.player().level() != world) return stop("DIMENSION_CHANGED");
        var dest = storage(destination);
        if (dest == null || destinationIdentity != null && dest != destinationIdentity) return stop("DESTINATION_CHANGED_OR_UNAVAILABLE");
        destinationIdentity = dest;
        var container = (Container) dest;
        observed = count(container);
        if (observed >= target) return carried == 0 ? Receipt.verified(progress()) : stop("TARGET_FILLED_CARGO_IN_BACKPACK");
        // A running hopper can drain the destination; cap the work of a single invocation.
        if (delivered >= target) return stop("DESTINATION_CONSUMING_STOCK");
        var src = storage(source);
        if (src == null || sourceIdentity != null && src != sourceIdentity) return stop("SOURCE_CHANGED_OR_UNAVAILABLE");
        sourceIdentity = src;
        boolean taking = carried == 0;
        BlockPos endpoint = taking ? source : destination;
        if (navigation == null) navigation = MachineAccess.approach(body,endpoint);
        var arrival = navigation.tick();
        if (arrival == null) return null;
        navigation.cancel();
        navigation = null;
        if (!arrival.state().equals("verified")) return stop(arrival.code());
        return taking ? load((Container) src, container) : unload(container);
    }

    private int count(Container inventory) {
        int result = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            var stack = inventory.getItem(i);
            if (matches(stack)) result += stack.getCount();
        }
        return result;
    }

    private boolean matches(ItemStack stack) {
        return !stack.isEmpty() && item.equals(WorldAccess.item(stack)) && ItemFacts.matches(world, stack, filter);
    }

    private static int capacity(Container dest, int slot, ItemStack stack) {
        var stored = dest.getItem(slot);
        if (!dest.canPlaceItem(slot, stack) || !stored.isEmpty() && !ItemStack.isSameItemSameComponents(stored, stack)) return 0;
        return Math.max(0, Math.min(stack.getMaxStackSize(), dest.getMaxStackSize(stack)) - stored.getCount());
    }

    private Receipt load(Container src, Container dest) {
        var pack = body.player().getInventory();
        for (packSlot = 0; packSlot < 36 && !pack.getItem(packSlot).isEmpty(); packSlot++) { }
        if (packSlot == 36) return stop("NEED_EMPTY_BACKPACK_SLOT");
        boolean found = false;
        for (int i = 0; i < src.getContainerSize(); i++) {
            var stack = src.getItem(i);
            if (!matches(stack)) continue;
            found = true;
            int room = 0;
            for (int j = 0; j < dest.getContainerSize(); j++) room = Math.max(room, capacity(dest, j, stack));
            int amount = Math.min(Math.min(target - observed, target - delivered), Math.min(stack.getCount(), room));
            if (amount == 0) continue;
            var receipt = move(source, false, i, packSlot, amount);
            if (!receipt.state().equals("verified")) return stop(receipt.code());
            carried = amount;
            cargo = pack.getItem(packSlot).copy();
            return null;
        }
        return stop(found ? "DESTINATION_FULL" : "SOURCE_EXHAUSTED");
    }

    private Receipt unload(Container dest) {
        var stack = body.player().getInventory().getItem(packSlot);
        if (!ItemStack.isSameItemSameComponents(cargo, stack) || stack.getCount() < carried) return stop("CARGO_CHANGED");
        int best = -1, room = 0;
        for (int i = 0; i < dest.getContainerSize(); i++) {
            int space = capacity(dest, i, stack);
            if (space > room) { best = i; room = space; }
        }
        if (best < 0) return stop("DESTINATION_FULL");
        int amount = Math.min(carried, Math.min(room, target - observed));
        var receipt = move(destination, true, packSlot, best, amount);
        if (!receipt.state().equals("verified")) return stop(receipt.code());
        delivered += amount;
        carried -= amount;
        observed = count(dest);
        if (observed >= target) return carried == 0 ? Receipt.verified(progress()) : stop("TARGET_FILLED_CARGO_IN_BACKPACK");
        return null;
    }

    private Receipt move(BlockPos endpoint, boolean fromPack, int from, int to, int amount) {
        var transfer = new ContainerWork.Move(fromPack, new JsonPrimitive(from), !fromPack, new JsonPrimitive(to), amount, item, filter);
        var work = ContainerWork.move(body, endpoint, null, transfer);
        try {
            var result = work.tick();
            return result == null ? Receipt.blocked("CONTACT_LOST") : result;
        } finally { work.cancel(); }
    }

    private Receipt stop(String code) { return delivered > 0 || carried > 0 ? Receipt.partial(code, progress()) : Receipt.blocked(code, progress()); }
    @Override public Object progress() {
        return Map.of("source", WorldAccess.coords(source), "destination", WorldAccess.coords(destination), "item", item,
                "target", target, "destinationCount", observed, "delivered", delivered, "inTransit", carried, "cargoSlot", carried > 0 ? packSlot : -1);
    }
    @Override public List<List<Integer>> recoveryTargets() { return List.of(WorldAccess.coords(source), WorldAccess.coords(destination)); }
    @Override public void cancel() { if (navigation != null) navigation.cancel(); }
}
