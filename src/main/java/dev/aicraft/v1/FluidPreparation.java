package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class FluidPreparation {
    private static final String BUCKET = "minecraft:bucket";
    private static final String COBBLESTONE = "minecraft:cobblestone";

    private FluidPreparation() {}

    static Map<String, Object> plan(ServerPlayer actor, BlockPos mineral, BlockPos fluid) {
        if (actor == null || mineral == null || fluid == null || !adjacent(mineral, fluid)) return Map.of();
        ServerLevel world = actor.level();
        var mineralState = WorldAccess.state(world, mineral);
        var state = WorldAccess.state(world, fluid);
        if (mineralState == null || state == null || !pureLiquid(state)) return Map.of();
        if (!allowed(actor,mineral) || !allowed(actor,fluid)) return Map.of();

        var liquid = state.getFluidState();
        boolean source = liquid.isSource();
        var eye = actor.getEyePosition();
        boolean directBucket = source && PlayerUse.sourceContact(actor, fluid, eye) != null;

        var result = new LinkedHashMap<String, Object>();
        result.put("position", WorldAccess.coords(fluid));
        result.put("block", WorldAccess.id(state));
        result.put("fluid", BuiltInRegistries.FLUID.getKey(liquid.getType()).toString());
        result.put("source", source);
        result.put("directBucket", directBucket);

        if (directBucket) {
            result.put("interact", Map.of(
                    "item", BUCKET,
                    "pos", WorldAccess.coords(fluid),
                    "block", WorldAccess.id(state)));
        }

        Direction sealFace = sealFace(actor, world, mineral, fluid, eye);
        if (sealFace != null) {
            result.put("seal", Map.of(
                    "op", "place",
                    "item", COBBLESTONE,
                    "face", sealFace.name().toLowerCase(Locale.ROOT),
                    "pos", WorldAccess.coords(fluid),
                    "block", WorldAccess.id(state)));
        }

        // A water pour is only proposed into a single enclosed cell, never onto an open lake.
        if (source && liquid.is(FluidTags.LAVA) && enclosedPour(actor,fluid.above())) {
            result.put("cool",Map.of("item","minecraft:water_bucket","pos",WorldAccess.coords(fluid.above()),
                    "block",WorldAccess.id(WorldAccess.state(world,fluid.above()))));
            result.put("hint","可向围挡内放水冷却，核实熔岩已凝固后收回水并复查矿面。");
        } else if (!directBucket && sealFace == null) {
            result.put("hint", liquid.is(FluidTags.LAVA)
                    ? "无法从当前眼位直接处理；请先从干岸接近或换目标，可受控引水冷却熔岩后重新检查。"
                    : "无法从当前眼位直接处理；请先从干岸接近或换目标后重新检查。");
        }
        return result;
    }

    private static boolean enclosedPour(ServerPlayer actor,BlockPos cell) {
        var world=actor.level();
        var state=WorldAccess.state(world,cell);
        if(state==null || !state.isAir() || !allowed(actor,cell) || actor.getBoundingBox().intersects(new AABB(cell))
                || world.environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES,cell))
            return false;
        boolean visible=false;
        for(var side:Direction.Plane.HORIZONTAL) {
            var p=cell.relative(side);
            var wall=WorldAccess.state(world,p);
            if(!SafeExcavation.dry(wall) || !allowed(actor,p) || !wall.isFaceSturdy(world,p,side.getOpposite())
                    || wall.getBlock() instanceof net.minecraft.world.level.block.LiquidBlockContainer
                    || wall.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) return false;
            visible |= WorldAccess.contact(actor,actor.getEyePosition(),p,side.getOpposite())!=null;
        }
        return visible;
    }

    private static boolean allowed(ServerPlayer actor, BlockPos pos) {
        var world=actor.level();
        return world.getWorldBorder().isWithinBounds(pos) && world.mayInteract(actor,pos)
                && WorldGuard.risk(world,pos).isEmpty();
    }

    private static boolean adjacent(BlockPos mineral, BlockPos fluid) {
        return Math.abs(mineral.getX() - fluid.getX())
                + Math.abs(mineral.getY() - fluid.getY())
                + Math.abs(mineral.getZ() - fluid.getZ()) == 1;
    }

    private static boolean pureLiquid(BlockState state) {
        if (state.getBlock() != Blocks.WATER && state.getBlock() != Blocks.LAVA) return false;
        var fluid = state.getFluidState();
        return !fluid.isEmpty() && (fluid.is(FluidTags.WATER) || fluid.is(FluidTags.LAVA));
    }

    private static Direction sealFace(ServerPlayer actor, ServerLevel world, BlockPos mineral, BlockPos fluid, Vec3 eye) {
        var targetBox = new AABB(fluid.getX(), fluid.getY(), fluid.getZ(),
                fluid.getX() + 1.0, fluid.getY() + 1.0, fluid.getZ() + 1.0);
        if (actor.getBoundingBox().intersects(targetBox)) return null;
        for (Direction face : Direction.values()) {
            BlockPos supportPos = fluid.relative(face.getOpposite());
            if (supportPos.equals(mineral)) continue;
            var support = WorldAccess.state(world, supportPos);
            if (support == null || !support.getFluidState().isEmpty()) continue;
            if (!support.isFaceSturdy(world, supportPos, face)) continue;
            if (!allowed(actor,supportPos) || !SafeExcavation.dry(support)) continue;
            if (WorldAccess.contact(actor, eye, supportPos, face) == null) continue;
            return face;
        }
        return null;
    }

    static Work seal(RobotBody body, BlockPos opening, BlockPos fluid) {
        if (body == null || opening == null || fluid == null) return null;
        var actor = body.player();
        if (actor == null || actor.isRemoved()) return null;
        var world = actor.level();
        var openingState = WorldAccess.state(world, opening);
        var fluidState = WorldAccess.state(world, fluid);
        if (openingState == null || fluidState == null
                || !naturalMineral(world, opening, openingState)
                || !pureLiquid(fluidState)
                || fluidState.getFluidState().isSource()
                || !fluidState.canBeReplaced()) return null;

        var planned = plan(actor, opening, fluid);
        if (!(planned.get("seal") instanceof Map<?, ?> seal)
                || !"place".equals(seal.get("op"))
                || !COBBLESTONE.equals(seal.get("item"))
                || !WorldAccess.coords(fluid).equals(seal.get("pos"))
                || !WorldAccess.id(fluidState).equals(seal.get("block"))) return null;
        var face = Direction.byName(String.valueOf(seal.get("face")));
        if (face == null) return null;
        var support = fluid.relative(face.getOpposite());
        var supportState = WorldAccess.state(world, support);
        if (support.equals(opening) || supportState == null
                || !supportState.getFluidState().isEmpty()
                || !supportState.isFaceSturdy(world, support, face)
                || !SafeExcavation.dry(supportState)
                || !allowed(actor, opening) || !allowed(actor, fluid) || !allowed(actor, support)
                || !inPlace(actor, fluid, support, face)
                || !safeStance(actor, fluid)
                || actor.containerMenu != actor.inventoryMenu || actor.isUsingItem()
                || !hasCobblestone(body, actor)) return null;

        var place = new BlockWork(body, fluid, BlockWork.Operation.PLACE, face,
                WorldAccess.id(fluidState), COBBLESTONE, Map.of(),
                WorldAccess.id(supportState), COBBLESTONE);
        return new SealWork(body, actor, world, opening, fluid, support, face,
                openingState, fluidState, supportState, place);
    }

    private static boolean naturalMineral(ServerLevel world, BlockPos pos, BlockState state) {
        return state != null && !state.isAir()
                && state.getFluidState().isEmpty()
                && state.getDestroySpeed(world, pos) >= 0.0F
                && state.isFaceSturdy(world, pos, Direction.UP)
                && !(state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlockContainer);
    }

    private static boolean hasCobblestone(RobotBody body, ServerPlayer actor) {
        return HandInventory.find(actor, body.cargoSlot(),
                stack -> CraftBatch.usable(stack)
                        && COBBLESTONE.equals(WorldAccess.item(stack))
                        && !PortableStorage.reserved(stack)) >= 0;
    }

    private static boolean inPlace(ServerPlayer actor, BlockPos fluid, BlockPos support, Direction face) {
        if (actor.getBoundingBox().intersects(new AABB(fluid))) return false;
        var eye = actor.getEyePosition();
        var reach = actor.blockInteractionRange() + 1.0;
        return eye.distanceToSqr(Vec3.atCenterOf(support)) <= reach * reach
                && WorldAccess.contact(actor, eye, support, face) != null;
    }

    private static boolean safeStance(ServerPlayer actor, BlockPos fluid) {
        if (actor.isRemoved() || !actor.onGround() || actor.isInWater() || actor.isInLava()) return false;
        var world = actor.level();
        var feet = actor.blockPosition();
        var below = feet.below();
        var feetState = WorldAccess.state(world, feet);
        var headState = WorldAccess.state(world, feet.above());
        var floorState = WorldAccess.state(world, below);
        return world.getWorldBorder().isWithinBounds(feet)
                && feetState != null && headState != null && floorState != null
                && feetState.getFluidState().isEmpty() && headState.getFluidState().isEmpty()
                && floorState.getFluidState().isEmpty()
                && SafeExcavation.dry(floorState)
                && floorState.isFaceSturdy(world, below, Direction.UP)
                && !actor.getBoundingBox().intersects(new AABB(fluid));
    }

    private static final class SealWork implements Work {
        private static final int MAX_TICKS = 60;

        private final RobotBody body;
        private final ServerPlayer actor;
        private final ServerLevel world;
        private final BlockPos opening, fluid, support, stance;
        private final Direction face;
        private final BlockState openingBefore, fluidBefore, supportBefore;
        private final BlockWork place;
        private int ticks;
        private boolean cancelled;

        private SealWork(RobotBody body, ServerPlayer actor, ServerLevel world,
                         BlockPos opening, BlockPos fluid, BlockPos support, Direction face,
                         BlockState openingBefore, BlockState fluidBefore, BlockState supportBefore,
                         BlockWork place) {
            this.body = body;
            this.actor = actor;
            this.world = world;
            this.opening = opening;
            this.stance = actor.blockPosition().immutable();
            this.fluid = fluid;
            this.support = support;
            this.face = face;
            this.openingBefore = openingBefore;
            this.fluidBefore = fluidBefore;
            this.supportBefore = supportBefore;
            this.place = place;
        }

        @Override public Receipt tick() {
            if (cancelled) return Receipt.blocked("SEAL_CANCELLED", evidence());
            if (ticks >= MAX_TICKS) return timeout();
            ticks++;
            if (actor.isRemoved() || actor.level() != world) return fail("TARGET_UNAVAILABLE");

            var openingNow = WorldAccess.state(world, opening);
            if (openingNow == null || !openingNow.equals(openingBefore)
                    || !naturalMineral(world, opening, openingNow)) return fail("OPENING_CHANGED");
            var fluidNow = WorldAccess.state(world, fluid);
            if (fluidNow == null || !fluidNow.equals(fluidBefore)
                    || !pureLiquid(fluidNow) || fluidNow.getFluidState().isSource())
                return fail("FLUID_CHANGED");
            var supportNow = WorldAccess.state(world, support);
            if (supportNow == null || !supportNow.equals(supportBefore)
                    || !supportNow.getFluidState().isEmpty()
                    || !supportNow.isFaceSturdy(world, support, face)
                    || !SafeExcavation.dry(supportNow)) return fail("SUPPORT_CHANGED");
            if (!allowed(actor, opening) || !allowed(actor, fluid) || !allowed(actor, support))
                return fail("PROTECTED_TARGET");
            if (!stance.equals(actor.blockPosition()) || !SafeExcavation.safeStanding(world,actor,stance)
                    || !inPlace(actor, fluid, support, face) || !safeStance(actor, fluid))
                return fail("UNSAFE_STANCE");
            if (actor.containerMenu != actor.inventoryMenu || actor.isUsingItem())
                return fail("BODY_BUSY");
            if (!hasCobblestone(body, actor)) return fail("COBBLESTONE_UNAVAILABLE");

            var result = place.tick();
            if (result == null) return ticks >= MAX_TICKS ? timeout() : null;
            if (!"verified".equals(result.state())) {
                place.cancel();
                return result;
            }

            var placed = WorldAccess.state(world, fluid);
            if (placed == null || !placed.is(Blocks.COBBLESTONE) || !placed.getFluidState().isEmpty())
                return partial("SEAL_BLOCK_MISMATCH");
            var supportAfter = WorldAccess.state(world, support);
            if (supportAfter == null || !supportAfter.equals(supportBefore)
                    || !supportAfter.isFaceSturdy(world, support, face))
                return partial("SEAL_SUPPORT_CHANGED");
            var openingAfter = WorldAccess.state(world, opening);
            if (openingAfter == null || !openingAfter.equals(openingBefore))
                return partial("SEAL_OPENING_CHANGED");

            var facts = evidence();
            facts.put("delegate", result.evidence());
            facts.put("placed", WorldAccess.coords(fluid));
            facts.put("placedBlock", WorldAccess.id(placed));
            return Receipt.verified(facts);
        }

        private Receipt timeout() {
            place.cancel();
            return Receipt.blocked("SEAL_TIMEOUT", evidence());
        }

        private Receipt fail(String code) {
            place.cancel();
            return Receipt.blocked(code, evidence());
        }

        private Receipt partial(String code) {
            place.cancel();
            return Receipt.partial(code, evidence());
        }

        private Map<String, Object> evidence() {
            var facts = new LinkedHashMap<String, Object>();
            facts.put("target", WorldAccess.coords(fluid));
            facts.put("support", WorldAccess.coords(support));
            facts.put("opening", WorldAccess.coords(opening));
            facts.put("stance", WorldAccess.coords(actor.blockPosition()));
            facts.put("dimension", WorldAccess.dimension(world));
            facts.put("face", face.name().toLowerCase(Locale.ROOT));
            facts.put("ticks", ticks);
            facts.put("before", fluidBefore.toString());
            var current = WorldAccess.state(world, fluid);
            if (current != null) facts.put("after", current.toString());
            return facts;
        }

        @Override public void cancel() {
            cancelled = true;
            place.cancel();
        }

        @Override public boolean yieldForDefense() {
            return place.yieldForDefense();
        }

        @Override public Object progress() {
            var facts = evidence();
            facts.put("delegate", place.progress());
            return facts;
        }

        @Override public java.util.List<java.util.List<Integer>> recoveryTargets() {
            return place.recoveryTargets();
        }
    }
}
