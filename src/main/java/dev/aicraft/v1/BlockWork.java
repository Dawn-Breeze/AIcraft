package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;

final class BlockWork implements Work {
    enum Operation { USE, PLACE }

    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos target, clicked;
    private final Operation operation;
    private final Direction face;
    private final String expected, item;
    private final Navigation navigate;
    private BlockState before;

    BlockWork(RobotBody body, BlockPos target, Operation operation, Direction face, String expected, String item) {
        this.body = body; this.target = target; this.operation = operation; this.face = face;
        this.expected = expected; this.item = item;
        actor = body.player(); world = actor.level();
        clicked = operation == Operation.PLACE ? target.relative(face.getOpposite()) : target;
        navigate = new Navigation(body, clicked, Navigation.Mode.TOUCH, null, face);
    }

    @Override public Receipt tick() {
        var state = WorldAccess.state(world, target);
        if (state == null || actor.level() != world) return Receipt.blocked("TARGET_UNAVAILABLE");
        if (before == null) before = state;
        if (state != before || expected != null && !expected.equals(WorldAccess.id(state))) return Receipt.blocked("TARGET_CHANGED", evidence(state));
        if (operation == Operation.PLACE && !state.canBeReplaced()) return Receipt.blocked("PLACE_TARGET_NOT_REPLACEABLE", evidence(state));
        if (actor.containerMenu != actor.inventoryMenu) return Receipt.blocked("MENU_BUSY");
        var arrived = navigate.tick();
        if (arrived == null || !arrived.state().equals("verified")) return arrived;
        if (!world.mayInteract(actor, clicked) || !world.mayInteract(actor, target)) return Receipt.blocked("ACTION_DENIED", evidence(state));
        var hand = heldHand();
        if (hand == null) return Receipt.blocked("ITEM_NOT_HELD", evidence(state));
        var hit = navigate.contact();
        var held = actor.getItemInHand(hand);
        int quantity = held.getCount();
        if (operation == Operation.PLACE) {
            var placement = new BlockPlaceContext(actor, hand, held, hit);
            if (!(held.getItem() instanceof BlockItem) || !placement.canPlace() || !placement.getClickedPos().equals(target)) {
                return Receipt.blocked("INVALID_PLACE_CONTACT", evidence(state));
            }
        }
        boolean wasSneaking = actor.isShiftKeyDown();
        try {
            if (operation == Operation.PLACE) actor.setShiftKeyDown(true);
            var result = RobotBody.use(actor, hit, hand);
            var after = WorldAccess.state(world, target);
            int remaining = actor.getItemInHand(hand).getCount();
            var evidence = evidence(after);
            boolean opened = actor.containerMenu != actor.inventoryMenu;
            evidence.put("consumedAction", result.consumesAction());
            evidence.put("openedMenu", opened);
            evidence.put("heldBefore", quantity);
            evidence.put("heldAfter", remaining);
            boolean verified = result.consumesAction() && (operation == Operation.PLACE
                    ? after != null && after != before && remaining < quantity
                    : after != null && after != before || opened || remaining != quantity);
            return verified ? Receipt.verified(evidence) : Receipt.blocked("EFFECT_UNCONFIRMED", evidence);
        } finally {
            actor.setShiftKeyDown(wasSneaking);
            if (actor.containerMenu != actor.inventoryMenu) actor.closeContainer();
        }
    }

    private InteractionHand heldHand() {
        if (item == null || item.equals(WorldAccess.item(actor.getMainHandItem()))) return InteractionHand.MAIN_HAND;
        if (item.equals(WorldAccess.item(actor.getOffhandItem()))) return InteractionHand.OFF_HAND;
        var inventory = actor.getInventory();
        for (int slot = 0; slot < 9; slot++) {
            if (!item.equals(WorldAccess.item(inventory.getItem(slot)))) continue;
            inventory.setSelectedSlot(slot);
            return InteractionHand.MAIN_HAND;
        }
        return null;
    }

    private Map<String, Object> evidence(BlockState after) {
        var result = new LinkedHashMap<String, Object>();
        result.put("target", WorldAccess.coords(target)); result.put("clicked", WorldAccess.coords(clicked));
        result.put("dimension", WorldAccess.dimension(world));
        var contact = navigate.contact();
        if (contact != null) result.put("face", contact.getDirection().getName());
        if (before != null) result.put("before", before.toString());
        if (after != null) result.put("after", after.toString());
        return result;
    }

    @Override public void cancel() { navigate.cancel(); }
    @Override public Object progress() { return evidence(WorldAccess.state(world, target)); }
}
