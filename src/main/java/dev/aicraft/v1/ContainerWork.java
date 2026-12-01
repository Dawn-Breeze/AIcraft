package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * Reads and edits every vanilla container without opening a menu.
 *
 * <p>Menus only exist for the player client. The server already has the {@link Container} behind every
 * block entity and vehicle, so this work walks into reach and then reads or writes the slots directly.
 * That covers chests (single and double), trapped chests, barrels, shulker boxes, hoppers, droppers,
 * dispensers, crafters, furnaces, blast furnaces, smokers, brewing stands, jukeboxes, campfires,
 * decorated pots, chiseled bookshelves, and the container minecarts and chest boats.
 *
 * <p>Slot indices are zero based. Backpack slots are 0..8 hotbar and 9..35 main inventory, matching the
 * contract the model already knows from 1.1.0.
 */
final class ContainerWork implements Work {
    /** A transfer request; a null side means "pick that slot automatically". */
    record Move(boolean fromPack, JsonElement from, boolean toPack, JsonElement to, int amount, String item, JsonObject components) {}

    /** Enable or disable crafter grid slots. */
    record SlotState(int[] slots, boolean disabled) {}

    private static final int BACKPACK_SIZE = 36;

    private record Target(Container container, String kind, BlockPos anchor, UUID entity, boolean doubled,
                          CrafterBlockEntity crafter, String error) {
        static Target error(String code) { return new Target(null, null, null, null, false, null, code); }
    }

    private final RobotBody body;
    private final BlockPos position;
    private final UUID entityId;
    private final Move move;
    private final SlotState slots;
    private final Navigation navigation;

    private ContainerWork(RobotBody body, BlockPos position, UUID entityId, Move move, SlotState slots) {
        this.body = body;
        this.position = position;
        this.entityId = entityId;
        this.move = move;
        this.slots = slots;
        this.navigation = position == null ? null : new Navigation(body, position, Navigation.Mode.TOUCH, null);
    }

    static Work inspect(RobotBody body, BlockPos position, UUID entityId) {
        return new ContainerWork(body, position, entityId, null, null);
    }

    static Work move(RobotBody body, BlockPos position, UUID entityId, Move move) {
        return new ContainerWork(body, position, entityId, move, null);
    }

    static Work take(RobotBody body, BlockPos position, UUID entityId, JsonElement slot, int amount, String item, JsonObject components) {
        return new ContainerWork(body, position, entityId,
                new Move(false, slot, true, null, amount, item, components), null);
    }

    static Work put(RobotBody body, BlockPos position, UUID entityId, JsonElement slot, int amount, String item, JsonObject components) {
        return new ContainerWork(body, position, entityId,
                new Move(true, null, false, slot, amount, item, components), null);
    }

    static Work configure(RobotBody body, BlockPos position, UUID entityId, int[] slots, boolean disabled) {
        return new ContainerWork(body, position, entityId, null, new SlotState(slots, disabled));
    }

    @Override public Receipt tick() {
        var actor = body.player();
        var world = actor.level();
        if (position != null && !actor.isWithinBlockInteractionRange(position, 0)) {
            var approach = navigation.tick();
            if (approach == null || !approach.state().equals("verified")) return approach;
        }
        var target = resolve(world, actor);
        if (target.error != null) return Receipt.blocked(target.error, target.anchor == null ? Map.of() : Map.of("position", WorldAccess.coords(target.anchor)));
        if (slots != null) return configure(world, target);
        if (move == null) return Receipt.verified(snapshot(world, target));
        return transfer(world, target, actor);
    }

    private Target resolve(ServerLevel world, ServerPlayer actor) {
        if (position != null) {
            if (!world.isLoaded(position)) return Target.error("TARGET_UNLOADED");
            BlockState state = world.getBlockState(position);
            BlockEntity entity = world.getBlockEntity(position);
            if (!(entity instanceof Container container)) return Target.error("NOT_A_CONTAINER");
            boolean doubled = false;
            if (entity instanceof ChestBlockEntity && state.getBlock() instanceof ChestBlock) {
                ChestType type = state.getValue(ChestBlock.TYPE);
                if (type != ChestType.SINGLE) {
                    var other = position.relative(ChestBlock.getConnectedDirection(state));
                    if (!(world.getBlockEntity(other) instanceof Container second)) return Target.error("DOUBLE_CHEST_INCOMPLETE");
                    container = new CompoundContainer(container, second);
                    doubled = true;
                }
            }
            CrafterBlockEntity crafter = entity instanceof CrafterBlockEntity found ? found : null;
            return new Target(container, WorldAccess.id(state), position, null, doubled, crafter, null);
        }
        if (entityId != null) {
            Entity found = world.getEntityInAnyDimension(entityId);
            if (found == null) return Target.error("ENTITY_NOT_FOUND");
            if (!(found instanceof Container container)) return Target.error("NOT_A_CONTAINER");
            if (!actor.isWithinEntityInteractionRange(found, 0)) return Target.error("ENTITY_OUT_OF_RANGE");
            String kind = BuiltInRegistries.ENTITY_TYPE.getKey(found.getType()).toString();
            return new Target(container, kind, found.blockPosition(), entityId, false, null, null);
        }
        return Target.error("NO_TARGET");
    }

    private Map<String, Object> snapshot(ServerLevel world, Target target) {
        var result = new LinkedHashMap<String, Object>(WorldAccess.inventory(world, target.container));
        result.put("dimension", WorldAccess.dimension(world));
        result.put("kind", target.kind);
        result.put("roles", roles(target));
        result.put("doubleChest", target.doubled);
        if (target.crafter != null) result.put("disabledSlots", disabledSlots(target.crafter));
        if (target.anchor != null) result.put("position", WorldAccess.coords(target.anchor));
        if (target.entity != null) result.put("entity", target.entity.toString());
        return result;
    }

    private static List<String> roles(Target target) {
        int size = target.container.getContainerSize();
        var roles = new ArrayList<String>(size);
        for (int i = 0; i < size; i++) roles.add("slot");
        switch (target.kind == null ? "" : target.kind) {
            case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> {
                if (size > 0) roles.set(0, "input");
                if (size > 1) roles.set(1, "fuel");
                if (size > 2) roles.set(2, "output");
            }
            case "minecraft:brewing_stand" -> {
                if (size > 0) roles.set(0, "bottle_0");
                if (size > 1) roles.set(1, "bottle_1");
                if (size > 2) roles.set(2, "bottle_2");
                if (size > 3) roles.set(3, "ingredient");
                if (size > 4) roles.set(4, "fuel");
            }
            case "minecraft:crafter" -> {
                for (int i = 0; i < size; i++) {
                    boolean disabled = i < 9 && target.crafter != null && target.crafter.isSlotDisabled(i);
                    roles.set(i, disabled ? "disabled" : "grid");
                }
            }
            case "minecraft:jukebox" -> {
                if (size > 0) roles.set(0, "disc");
            }
            case "minecraft:decorated_pot" -> {
                if (size > 0) roles.set(0, "item");
            }
            default -> { }
        }
        return roles;
    }

    private static List<Integer> disabledSlots(CrafterBlockEntity crafter) {
        var result = new ArrayList<Integer>();
        for (int i = 0; i < Math.min(9, crafter.getContainerSize()); i++) if (crafter.isSlotDisabled(i)) result.add(i);
        return result;
    }

    private Receipt configure(ServerLevel world, Target target) {
        if (target.crafter == null) return Receipt.blocked("NOT_CONFIGURABLE", Map.of("kind", String.valueOf(target.kind)));
        var before = new ArrayList<Boolean>();
        for (int slot : slots.slots()) before.add(target.crafter.isSlotDisabled(slot));
        for (int slot : slots.slots()) target.crafter.setSlotState(slot, !slots.disabled());
        target.crafter.setChanged();
        var entries = new ArrayList<Map<String, Object>>();
        boolean verified = true;
        for (int i = 0; i < slots.slots().length; i++) {
            int slot = slots.slots()[i];
            boolean now = target.crafter.isSlotDisabled(slot);
            if (now != slots.disabled()) verified = false;
            entries.add(Map.of("slot", slot, "before", before.get(i), "after", now));
        }
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("kind", target.kind);
        evidence.put("dimension", WorldAccess.dimension(world));
        evidence.put("disabled", slots.disabled());
        if (target.anchor != null) evidence.put("position", WorldAccess.coords(target.anchor));
        evidence.put("slots", entries);
        evidence.put("disabledSlots", disabledSlots(target.crafter));
        return verified ? Receipt.verified(evidence) : Receipt.blocked("CONFIGURE_NOT_VERIFIED", evidence);
    }

    private Receipt transfer(ServerLevel world, Target target, ServerPlayer actor) {
        Container container = target.container;
        int size = container.getContainerSize();
        var inventory = actor.getInventory();
        int from;
        try {
            from = move.from() != null ? resolveSlot(move.from(), move.fromPack(), size, "from")
                    : move.fromPack() ? autoBackpack(actor, move.item, true)
                    : autoContainer(container, ItemStack.EMPTY, move.item, true);
        } catch (IllegalArgumentException bad) {
            return Receipt.blocked("SLOT_INVALID", Map.of("from", bad.getMessage()));
        }
        if (from < 0) return Receipt.blocked("SOURCE_SLOT_NOT_FOUND", Map.of("side", move.fromPack() ? "backpack" : target.kind));
        if (from >= (move.fromPack() ? BACKPACK_SIZE : size)) return Receipt.blocked("SLOT_INVALID", Map.of("from", from));
        ItemStack source = read(inventory, container, move.fromPack(), from);
        int to;
        try {
            to = move.to() != null ? resolveSlot(move.to(), move.toPack(), size, "to")
                    : move.toPack() ? autoBackpack(actor, wantedItem(move.item, source), false)
                    : autoContainer(container, source, move.item, false);
        } catch (IllegalArgumentException bad) {
            return Receipt.blocked("SLOT_INVALID", Map.of("to", bad.getMessage()));
        }
        if (to < 0) return Receipt.blocked("DESTINATION_SLOT_NOT_FOUND", Map.of("side", move.toPack() ? "backpack" : target.kind));
        if (to >= (move.toPack() ? BACKPACK_SIZE : size)) return Receipt.blocked("SLOT_INVALID", Map.of("to", to));
        if (!move.fromPack() && !move.toPack() && from == to) return Receipt.blocked("SLOT_INVALID", Map.of("slot", from));
        if (!move.toPack() && target.crafter != null && target.crafter.isSlotDisabled(to)) {
            return Receipt.blocked("SLOT_DISABLED", Map.of("slot", to, "disabledSlots", disabledSlots(target.crafter)));
        }
        ItemStack destination = read(inventory, container, move.toPack(), to);
        if (source.isEmpty()) return Receipt.blocked("SOURCE_EMPTY", Map.of("slot", from, "side", move.fromPack() ? "backpack" : target.kind));
        if (move.item != null && !move.item.equals(WorldAccess.item(source))) {
            return Receipt.blocked("SOURCE_ITEM_MISMATCH", Map.of("source", ItemFacts.stack(world, source)));
        }
        if (!ItemFacts.matches(world, source, move.components)) {
            return Receipt.blocked("SOURCE_COMPONENTS_MISMATCH", Map.of("source", ItemFacts.stack(world, source)));
        }
        if (!destination.isEmpty() && !ItemStack.isSameItemSameComponents(destination, source)) {
            return Receipt.blocked("DESTINATION_OCCUPIED_BY_OTHER_ITEM", Map.of("destination", ItemFacts.stack(world, destination)));
        }
        int limit = Math.min(source.getMaxStackSize(), move.toPack() ? source.getMaxStackSize() : container.getMaxStackSize(source));
        int capacity = limit - destination.getCount();
        if (move.amount > source.getCount()) {
            return Receipt.blocked("SOURCE_TOO_SMALL", Map.of("source", ItemFacts.stack(world, source), "amount", move.amount));
        }
        if (move.amount > capacity) {
            return Receipt.blocked("DESTINATION_FULL", Map.of("destination", ItemFacts.stack(world, destination), "capacity", capacity));
        }
        if (!move.toPack() && !container.canPlaceItem(to, source)) {
            return Receipt.blocked("DESTINATION_REJECTS_ITEM", Map.of("slot", to, "item", WorldAccess.item(source)));
        }
        ItemStack sourceBefore = source.copy();
        ItemStack destinationBefore = destination.copy();
        int removedRequested = move.amount;
        ItemStack remaining = sourceBefore.copy();
        remaining.shrink(removedRequested);
        write(inventory, container, move.fromPack(), from, remaining.isEmpty() ? ItemStack.EMPTY : remaining);
        ItemStack merged;
        if (destinationBefore.isEmpty()) {
            merged = sourceBefore.copy();
            merged.setCount(removedRequested);
        } else {
            merged = destinationBefore.copy();
            merged.grow(removedRequested);
        }
        write(inventory, container, move.toPack(), to, merged);
        container.setChanged();
        int moved = count(read(inventory, container, move.toPack(), to), sourceBefore) - destinationBefore.getCount();
        int removed = sourceBefore.getCount() - count(read(inventory, container, move.fromPack(), from), sourceBefore);
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("kind", target.kind);
        evidence.put("dimension", WorldAccess.dimension(world));
        if (target.anchor != null) evidence.put("position", WorldAccess.coords(target.anchor));
        if (target.doubled) evidence.put("doubleChest", true);
        evidence.put("from", Map.of("backpack", move.fromPack(), "slot", from,
                "before", ItemFacts.stack(world, sourceBefore), "after", ItemFacts.stack(world, read(inventory, container, move.fromPack(), from))));
        evidence.put("to", Map.of("backpack", move.toPack(), "slot", to,
                "before", ItemFacts.stack(world, destinationBefore), "after", ItemFacts.stack(world, read(inventory, container, move.toPack(), to))));
        evidence.put("moved", moved);
        evidence.put("removed", removed);
        evidence.put("requested", move.amount);
        return moved == move.amount && removed == move.amount
                ? Receipt.verified(evidence) : Receipt.blocked("TRANSFER_NOT_VERIFIED", evidence);
    }

    /** Zero based index, or a one based {row,column} address on the container's actual grid. */
    private static int resolveSlot(JsonElement value, boolean pack, int size, String name) {
        if (value.isJsonObject()) {
            var address = value.getAsJsonObject();
            if (!address.keySet().equals(Set.of("row", "column"))) throw new IllegalArgumentException("SLOT_EXPECTED_ROW_COLUMN " + name);
            int total = pack ? 27 : size;
            int width = pack ? 9 : size == 9 ? 3 : Math.min(9, Math.max(size, 1));
            int rows = (total + width - 1) / width;
            int row = intValue(address.get("row"), name + ".row", 1, rows);
            int column = intValue(address.get("column"), name + ".column", 1, width);
            return (row - 1) * width + column - 1 + (pack ? 9 : 0);
        }
        return intValue(value, name, 0, (pack ? BACKPACK_SIZE : size) - 1);
    }

    private static int intValue(JsonElement value, String name, int min, int max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("SLOT_EXPECTED_NUMBER " + name);
        }
        int result = value.getAsInt();
        if (result < min || result > max) throw new IllegalArgumentException("SLOT_OUT_OF_RANGE " + name + " " + result + " not in " + min + ".." + max);
        return result;
    }

    private static String wantedItem(String requested, ItemStack source) {
        if (requested != null) return requested;
        return source.isEmpty() ? null : WorldAccess.item(source);
    }

    private static ItemStack read(net.minecraft.world.entity.player.Inventory inventory, Container container, boolean pack, int slot) {
        return pack ? inventory.getItem(slot) : container.getItem(slot);
    }

    private static void write(net.minecraft.world.entity.player.Inventory inventory, Container container, boolean pack, int slot, ItemStack stack) {
        if (pack) inventory.setItem(slot, stack);
        else container.setItem(slot, stack);
    }

    private static int count(ItemStack stack, ItemStack reference) {
        return ItemStack.isSameItemSameComponents(stack, reference) ? stack.getCount() : 0;
    }

    /** First backpack slot that already holds {@code item} (source) or can accept it (destination). */
    private static int autoBackpack(ServerPlayer actor, String item, boolean source) {
        var inventory = actor.getInventory();
        if (item != null) {
            for (int i = 0; i < BACKPACK_SIZE; i++) {
                var stack = inventory.getItem(i);
                if (stack.isEmpty() || !item.equals(WorldAccess.item(stack))) continue;
                if (source || stack.getCount() < stack.getMaxStackSize()) return i;
            }
        }
        for (int i = 0; i < BACKPACK_SIZE; i++) {
            var stack = inventory.getItem(i);
            if (source ? !stack.isEmpty() : stack.isEmpty()) return i;
        }
        return -1;
    }

    /** First container slot that already holds the item (source) or can accept it (destination). */
    private static int autoContainer(Container container, ItemStack reference, String item, boolean source) {
        boolean hasReference = reference != null && !reference.isEmpty();
        String wanted = item != null ? item : hasReference ? WorldAccess.item(reference) : null;
        for (int i = 0; i < container.getContainerSize(); i++) {
            var stack = container.getItem(i);
            boolean matches = wanted != null && !stack.isEmpty() && wanted.equals(WorldAccess.item(stack));
            if (source) {
                if (!stack.isEmpty() && (wanted == null || matches)) return i;
                continue;
            }
            if (container instanceof CrafterBlockEntity crafter && crafter.isSlotDisabled(i)) continue;
            if (hasReference && !container.canPlaceItem(i, reference)) continue;
            if (stack.isEmpty()) return i;
            if (matches && stack.getCount() < Math.min(stack.getMaxStackSize(), container.getMaxStackSize(reference))) return i;
        }
        return -1;
    }

    @Override public void cancel() {
        if (navigation != null) navigation.cancel();
    }
}
