package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Breaks blocks one at a time, only through vanilla survival means.
 *
 * <p>Every block goes through the steps a survival client would: walk into interaction range, look
 * at a visible face, accumulate the block's real destroy progress (tool speed, efficiency, effects)
 * tick by tick, then hand the block to {@code ServerPlayerGameMode.destroyBlock}, which applies the
 * vanilla tool durability wear and the vanilla drop rules. There is deliberately no path that
 * removes a block state directly: the old "place air with replace" shortcut is gone.
 */
final class BreakWork implements Work {
    private static final int MINING_TIMEOUT = 2400;
    private static final double DROP_RADIUS = 2.5;

    private final RobotBody body;
    private final List<BlockPos> targets;
    private final String tool;
    private final String expected;
    private final HandInventory.Mining miningMode;

    private final List<Map<String, Object>> broken = new ArrayList<>();
    private final List<Map<String, Object>> failed = new ArrayList<>();
    private final List<Map<String, Object>> skipped = new ArrayList<>();
    private int cursor;
    private BlockPos target;
    private Navigation navigate;
    private BlockHitResult contact;
    private BlockState before;
    private Set<UUID> dropsBefore;
    private ItemStack heldBefore;
    private int miningTicks;
    private float progress;
    private Predicate<BlockPos> guard;
    private boolean trackDropIds, wading;
    private ControlledDescent descent;
    BreakWork descending(ControlledDescent owner){
        descent=java.util.Objects.requireNonNull(owner);
        return stationaryWithGuard(owner::mayOpen);
    }
    private final Map<UUID,String> observedDrops=new HashMap<>();

    BreakWork(RobotBody body, List<BlockPos> targets, String tool, String expected, HandInventory.Mining miningMode) {
        this.body = body;
        this.targets = targets;
        this.tool = tool;
        this.expected = expected;
        this.miningMode = miningMode;
    }

    BreakWork stationaryWithGuard(Predicate<BlockPos> guard) {
        this.guard=guard;
        return this;
    }

    BreakWork trackDrops() {
        trackDropIds=true;
        return this;
    }

    BreakWork wading() { wading=true; return this; }

    @Override public Receipt tick() {
        var actor = body.player();
        var world = actor.level();
        if (!body.online() || !actor.isAlive()) return Receipt.blocked("BODY_UNAVAILABLE", summary(actor));
        if (actor.containerMenu != actor.inventoryMenu) return Receipt.blocked("MENU_BUSY", summary(actor));
        while (cursor < targets.size()) {
            if (target == null && !begin(actor, world)) continue;
            var now = WorldAccess.state(world, target);
            if(descent==null&&actor.onGround()&&(target.equals(actor.getOnPos())||target.equals(actor.blockPosition().below()))){
                fail(actor,"STANDING_ON_TARGET",Map.of("alternative","world.descend"));continue;
            }
            if (now == null) { fail(actor, "TARGET_UNLOADED", null); continue; }
            if (now != before) { fail(actor, "TARGET_CHANGED", Map.of("now", now.toString())); continue; }
            if (guard!=null && !guard.test(target)) { fail(actor, "UNSAFE_EXCAVATION", null); continue; }
            GuideFeed.mining(WorldAccess.dimension(world),target);
            if (navigate != null) {
                var arrived = navigate.tick();
                if (arrived == null) return null;
                if (!"verified".equals(arrived.state())) {
                    fail(actor, arrived.code(), arrived.evidence());
                    continue;
                }
                contact = navigate.contact();
                navigate.cancel();
                navigate = null;
                if (contact == null) { fail(actor, "CONTACT_LOST", null); continue; }
                var selectionFailure = prepareTool(actor, world);
                if (selectionFailure != null) {
                    body.miningFeedback.target = before;
                    fail(actor, selectionFailure, Map.of("held", WorldAccess.item(actor.getMainHandItem()),
                            "requestedTool", tool == null ? "" : tool, "block", WorldAccess.id(before)));
                    continue;
                }
            }
            if (contact == null) { fail(actor, "CONTACT_LOST", null); continue; }
            if (guard!=null) {
                contact=WorldAccess.contact(actor,actor.getEyePosition(),target);
                if (contact==null || !actor.onGround() && !wading || !WorldAccess.standable(world,actor,actor.blockPosition())
                        && !(descent!=null && descent.supportedForCut())
                        && !(wading && WaterWork.wading(actor,actor.blockPosition()))) {
                    fail(actor,"UNSAFE_OR_LOST_MINING_STANCE",null);
                    continue;
                }
                if (!ItemStack.isSameItemSameComponents(heldBefore,actor.getMainHandItem())) {
                    var failure=prepareTool(actor,world);
                    if (failure!=null) { fail(actor,failure,null); continue; }
                    progress=0;
                }
            }
            body.lookAt(contact.getLocation());
            if (!actor.isWithinBlockInteractionRange(target, 1.0)) { fail(actor, "OUT_OF_REACH", null); continue; }
            float step = before.getDestroyProgress(actor, world, target);
            if (step <= 0f) { fail(actor, "UNBREAKABLE", Map.of("destroyProgress", step)); continue; }
            actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            body.miningFeedback.observe(body, before, step);
            progress += step;
            miningTicks++;
            if (progress < 1f) {
                if (miningTicks > MINING_TIMEOUT) { fail(actor, "BREAK_TIMEOUT", Map.of("progress", progress)); continue; }
                return null;
            }
            destroy(actor, world);
        }
        return result(actor);
    }

    private boolean begin(ServerPlayer actor, ServerLevel world) {
        target = targets.get(cursor).immutable();
        navigate = null;
        contact = null;
        before = null;
        dropsBefore = null;
        heldBefore = null;
        miningTicks = 0;
        progress = 0f;
        var state = WorldAccess.state(world, target);
        if (state == null) { fail(actor, "CHUNK_UNLOADED", null); return false; }
        if (state.isAir()) { skipped.add(entry(target, "ALREADY_AIR")); advance(); return false; }
        if (expected != null && !expected.equals(WorldAccess.id(state))) {
            fail(actor, "TARGET_CHANGED", Map.of("now", state.toString()));
            return false;
        }
        if (!world.mayInteract(actor, target)) { fail(actor, "ACTION_DENIED", null); return false; }
        before = state;
        dropsBefore = itemIds(world, target);
        if (guard!=null) {
            if (!guard.test(target)) { fail(actor,"UNSAFE_EXCAVATION",null); return false; }
            contact=WorldAccess.contact(actor,actor.getEyePosition(),target);
            if (contact==null) { fail(actor,"CONTACT_LOST",null); return false; }
            var failure=prepareTool(actor,world);
            if (failure!=null) { fail(actor,failure,null); return false; }
        } else {
            navigate = new Navigation(body, target, Navigation.Mode.TOUCH, null);
        }
        return true;
    }

    private void destroy(ServerPlayer actor, ServerLevel world) {
        if(WorldGuard.denyBreak(actor,target)){fail(actor,"MACHINE_PROTECTED",Map.of());return;}
        boolean destroyed = actor.gameMode.destroyBlock(target);
        var after = WorldAccess.state(world, target);
        var afterHand = actor.getMainHandItem().copy();
        var record = entry(target, "BROKEN");
        record.put("before", before.toString());
        record.put("after", after == null ? null : after.toString());
        record.put("miningTicks", miningTicks);
        record.put("destroyed", destroyed);
        var held = new LinkedHashMap<String, Object>();
        held.put("item", heldBefore.isEmpty() ? null : WorldAccess.item(heldBefore));
        held.put("countBefore", heldBefore.getCount());
        held.put("countAfter", afterHand.getCount());
        held.put("damageBefore", heldBefore.getDamageValue());
        held.put("damageAfter", afterHand.isEmpty() ? -1 : afterHand.getDamageValue());
        held.put("broke", !heldBefore.isEmpty() && afterHand.isEmpty());
        record.put("held", held);
        record.put("drops", newDrops(world, target, dropsBefore));
        if (destroyed && after != null && !after.equals(before)) {
            body.recordBreak(target);
            broken.add(record);
        } else {
            record.put("state", "DESTROY_REJECTED");
            failed.add(record);
        }
        advance();
    }

    boolean missingTool() { return missingTool; }
    private boolean missingTool;
    private void fail(ServerPlayer actor, String code, Object detail) {
        if ("NO_SUITABLE_TOOL".equals(code)) missingTool=true;
        var record = entry(target, code);
        if (detail != null) record.put("detail", detail);
        record.put("dimension", WorldAccess.dimension(actor.level()));
        failed.add(record);
        advance();
    }

    private void advance() {
        if (navigate != null) { navigate.cancel(); navigate = null; }
        contact = null;
        before = null;
        dropsBefore = null;
        heldBefore = null;
        target = null;
        cursor++;
    }

    private String prepareTool(ServerPlayer actor, ServerLevel world) {
        if (miningMode != HandInventory.Mining.HELD) {
            int selected = HandInventory.selectTool(body, before, tool, miningMode, 3, true);
            if (selected < 0 && (tool != null || before.requiresCorrectToolForDrops()
                    || miningMode != HandInventory.Mining.AUTO)) return "NO_SUITABLE_TOOL";
        }
        var held = actor.getMainHandItem();
        if (PortableStorage.reserved(held)) return "PORTABLE_GEAR_PROTECTED";
        if (!held.canDestroyBlock(before, world, target, actor)) return "CANNOT_DESTROY";
        heldBefore = held.copy();
        return null;
    }

    private static Set<UUID> itemIds(ServerLevel world, BlockPos pos) {
        var ids = new HashSet<UUID>();
        for (var item : world.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(DROP_RADIUS))) if(!Discard.marked(item))ids.add(item.getUUID());
        return ids;
    }

    private List<Map<String, Object>> newDrops(ServerLevel world, BlockPos pos, Set<UUID> known) {
        var drops = new ArrayList<Map<String, Object>>();
        for (var item : world.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(DROP_RADIUS))) {
            if(Discard.marked(item))continue;
            if (known != null && known.contains(item.getUUID())) continue;
            var record = new LinkedHashMap<String, Object>();
            String id=WorldAccess.item(item.getItem());
            record.put("item", id);
            record.put("count", item.getItem().getCount());
            record.put("position", WorldAccess.coords(item.blockPosition()));
            if (guard!=null || trackDropIds) observedDrops.put(item.getUUID(),id);
            drops.add(record);
        }
        return drops;
    }

    Set<UUID> matchingDrops(String item) {
        var matches=new HashSet<UUID>();
        observedDrops.forEach((id, kind) -> { if (kind.equals(item)) matches.add(id); });
        return matches;
    }

    private Receipt result(ServerPlayer actor) {
        var evidence = summary(actor);
        evidence.put("broken", broken);
        evidence.put("failed", failed);
        evidence.put("skipped", skipped);
        if (failed.isEmpty()) return Receipt.verified(evidence);
        return broken.isEmpty() ? Receipt.blocked("BREAK_INCOMPLETE", evidence) : Receipt.partial("BREAK_INCOMPLETE", evidence);
    }

    private Map<String, Object> summary(ServerPlayer actor) {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("dimension", WorldAccess.dimension(actor.level()));
        evidence.put("position", WorldAccess.coords(actor.blockPosition()));
        evidence.put("total", targets.size());
        evidence.put("brokenCount", broken.size());
        evidence.put("failedCount", failed.size());
        evidence.put("skippedCount", skipped.size());
        return evidence;
    }

    private static Map<String, Object> entry(BlockPos pos, String code) {
        var record = new LinkedHashMap<String, Object>();
        record.put("position", WorldAccess.coords(pos));
        record.put("state", code);
        return record;
    }

    @Override public boolean yieldForDefense() { return navigate!=null && navigate.yieldForDefense(); }
    @Override public void cancel() {
        if (navigate != null) navigate.cancel();
        navigate = null;
        contact = null;
    }

    @Override public Object progress() {
        return Map.of("broken", broken.size(), "remaining", Math.max(0, targets.size() - cursor), "total", targets.size());
    }
}
