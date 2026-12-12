package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Opens one short step at a time, checking the live footing before each survival edit. */
final class DropRecovery implements Work {
    private static final int MAX_STEPS=12, MAX_SUPPORTS=6, STEP_TICKS=65;
    private static final int[] LEVELS={0,1,-1};
    private record Step(BlockPos from,BlockPos to,List<BlockPos> clearance,BlockPos support) {
        boolean pillar() { return from.equals(support); }
    }

    private final RobotBody body;
    private final ServerPlayer player;
    private final ServerLevel world;
    private final ItemEntity item;
    private final List<BlockPos> opened, supports;
    private final int breakLimit;
    private final Set<BlockPos> visited=new HashSet<>();
    private final Set<Step> rejected=new HashSet<>();
    private Step step;
    private Navigation walk;
    private BreakWork breaking;
    private BlockPos opening;
    private int elapsed, moveTicks, steps;
    private String obstruction="DROP_HAS_NO_SAFE_APPROACH";

    DropRecovery(RobotBody body,ItemEntity item,List<BlockPos> opened,List<BlockPos> supports,int breakLimit) {
        this.body=body;
        player=body.player();
        world=player.level();
        this.item=item;
        this.opened=opened;
        this.supports=supports;
        this.breakLimit=breakLimit;
    }

    @Override public Receipt tick() {
        if (++elapsed>420 || steps>=MAX_STEPS) return Receipt.blocked(obstruction);
        if (breaking!=null) return breakTick();
        if (walk!=null) return walkTick();
        var feet=player.blockPosition().immutable();
        if (step!=null && step.pillar() && supports.contains(step.support)) {
            if (player.onGround() && feet.equals(step.to)) completeStep();
            else if (++moveTicks>STEP_TICKS) return reject("DROP_PILLAR_LANDING_UNCONFIRMED");
            return null;
        }
        if (step==null) {
            if (!player.onGround()) { body.stop(); return null; }
            if (!SafeExcavation.safeStanding(world,player,feet) || feet.distSqr(item.blockPosition())>12*12)
                return Receipt.blocked("DROP_RECOVERY_NEEDS_SAFE_FOOTING");
            visited.add(feet);
            step=chooseStep(feet);
            if (step==null) return Receipt.blocked(obstruction);
        }
        if (step.pillar() && moveTicks>0) return pillarTick();
        if (!feet.equals(step.from) || !player.onGround()) return reject("DROP_RECOVERY_FOOTING_CHANGED");
        for (var pos : step.clearance) {
            var state=WorldAccess.state(world,pos);
            if (free(pos,state)) continue;
            if (!canOpen(step.from,pos,state) || opened.size()>=breakLimit) return reject("DROP_OBSTRUCTION_UNSAFE");
            opening=pos;
            breaking=new BreakWork(body,List.of(pos),null,WorldAccess.id(state),HandInventory.Mining.AUTO)
                    .stationaryWithGuard(at -> player.blockPosition().equals(step.from) && opened.size()<breakLimit
                            && canOpen(step.from,at,WorldAccess.state(world,at)));
            return null;
        }
        if (step.pillar()) return pillarTick();
        if (step.support!=null && !stable(step.support) && !place(step.support)) return reject("DROP_SUPPORT_UNAVAILABLE");
        if (step.from.equals(step.to)) { completeStep(); return null; }
        if (!SafeExcavation.safeStanding(world,player,step.to)) return reject("DROP_RECOVERY_UNSAFE_STEP");
        walk=new Navigation(body,step.to,Navigation.Mode.FEET,null).traversalOnly();
        return null;
    }

    private Step chooseStep(BlockPos feet) {
        var obstruction=ray(world,player,eye(player,feet),item.getEyePosition());
        if (withinReach(player,Vec3.atBottomCenterOf(feet),item) && obstruction!=null) {
            var edge=new Step(feet,feet,List.of(obstruction),null);
            if (!rejected.contains(edge) && opened.size()<breakLimit
                    && canOpen(feet,obstruction,WorldAccess.state(world,obstruction))
                    && WorldAccess.contact(player,player.getEyePosition(),obstruction)!=null) return edge;
        }
        Step best=null;
        double bestScore=score(feet)+1.5;
        for (var side : Direction.Plane.HORIZONTAL) {
            for (int dy : LEVELS) {
                var dest=feet.relative(side).above(dy);
                if (visited.contains(dest)) continue;
                var edge=step(feet,dest,dy);
                if (edge==null || rejected.contains(edge)) continue;
                double score=score(dest)+edge.clearance.size()*.38+(edge.support==null?0:.55);
                if (score<bestScore) { best=edge; bestScore=score; }
            }
        }
        if (item.getY()>feet.getY()+2 && !visited.contains(feet.above()) && canPlace(feet)
                && free(feet.above(),WorldAccess.state(world,feet.above()))
                && free(feet.above(2),WorldAccess.state(world,feet.above(2)))
                && free(feet.above(3),WorldAccess.state(world,feet.above(3)))) {
            var pillar=new Step(feet,feet.above(),List.of(),feet);
            if (!rejected.contains(pillar) && score(pillar.to)+.6<bestScore) best=pillar;
        }
        return best;
    }

    private double score(BlockPos feet) {
        var from=Vec3.atBottomCenterOf(feet);
        var delta=item.position().subtract(from);
        double penalty=withinReach(player,from,item) && ray(world,player,eye(player,feet),item.getEyePosition())==null?-2:0;
        return delta.horizontalDistance()+1.4*Math.abs(delta.y-.8)+penalty;
    }

    private Step step(BlockPos from,BlockPos to,int dy) {
        var support=to.below();
        if (stable(support)) support=null;
        else if (!canPlace(support)) return null;
        var clearance=switch (dy) {
            case -1 -> List.of(to.above(2),to.above(),to);
            case 1 -> List.of(from.above(2),to.above(),to);
            default -> List.of(to.above(),to);
        };
        var blocked=new ArrayList<BlockPos>();
        for (var pos : clearance) {
            var state=WorldAccess.state(world,pos);
            if (free(pos,state)) continue;
            if (support!=null && pos.equals(support) || !canOpen(from,pos,state)) return null;
            blocked.add(pos);
        }
        return opened.size()+blocked.size()>breakLimit?null:new Step(from,to,List.copyOf(blocked),support);
    }

    private boolean canOpen(BlockPos from,BlockPos pos,BlockState state) {
        return pos.distSqr(item.blockPosition())<=7*7 && !pos.equals(from.below()) && !pos.equals(from)
                && !pos.equals(from.above()) && !pos.equals(item.blockPosition().below())
                && !body.excavationPassages().contains(world,pos.above())
                && (SafeExcavation.natural(state) || state!=null && (state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)
                    || state.is(BlockTags.PLANKS) || state.is(BlockTags.WOOL) || state.is(Blocks.COBBLESTONE)
                    || state.is(Blocks.COBBLED_DEEPSLATE)))
                && SafeExcavation.safeToOpen(world,player,pos,state);
    }

    private boolean stable(BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        return SafeExcavation.dry(state) && !(state.getBlock() instanceof FallingBlock)
                && state.isFaceSturdy(world,pos,Direction.UP);
    }

    private boolean free(BlockPos pos,BlockState state) {
        return SafeExcavation.dry(state) && state.getCollisionShape(world,pos).isEmpty();
    }

    private boolean canPlace(BlockPos pos) {
        var state=WorldAccess.state(world,pos);
        if (supports.size()>=MAX_SUPPORTS || state==null || !state.isAir() || pos.distSqr(item.blockPosition())>7*7
                || pos.equals(item.blockPosition()) || !world.mayInteract(player,pos)
                || player.blockActionRestricted(world,pos,player.gameMode.getGameModeForPlayer())) return false;
        for (var side : Direction.values()) {
            if (!SafeExcavation.dry(WorldAccess.state(world,pos.relative(side)))) return false;
        }
        return true;
    }

    private int supportSlot(BlockPos pos) {
        var inventory=player.getInventory();
        int best=-1, score=-1;
        for (int slot=0;slot<36;slot++) {
            var stack=inventory.getItem(slot);
            if (PortableStorage.reserved(stack) || !(stack.getItem() instanceof BlockItem type)) continue;
            var state=type.getBlock().defaultBlockState();
            if (!SafeExcavation.dry(state) || state.hasBlockEntity() || state.isSignalSource()
                    || state.is(Blocks.TNT) || state.getBlock() instanceof FallingBlock
                    || !Block.isShapeFullBlock(state.getCollisionShape(world,pos))) continue;
            int priority=SafeExcavation.natural(state) || state.is(Blocks.COBBLESTONE) || state.is(Blocks.COBBLED_DEEPSLATE)
                    ?128:state.is(BlockTags.PLANKS) || state.is(BlockTags.WOOL)?64:0;
            int weight=priority+stack.getCount();
            if (weight>score) { score=weight; best=slot; }
        }
        return best;
    }

    private boolean place(BlockPos pos) {
        if (!canPlace(pos)) return false;
        int slot=supportSlot(pos);
        if (slot<0) return false;
        for (var side : Direction.values()) {
            var anchor=pos.relative(side);
            var state=WorldAccess.state(world,anchor);
            if (!SafeExcavation.dry(state) || state.hasBlockEntity() || state.getBlock() instanceof FallingBlock
                    || !state.isFaceSturdy(world,anchor,side.getOpposite())) continue;
            var hit=WorldAccess.contact(player,player.getEyePosition(),anchor,side.getOpposite());
            if (hit==null || HandInventory.hold(player,slot)<0) continue;
            body.lookAt(hit.getLocation());
            boolean crouching=player.isShiftKeyDown();
            player.setShiftKeyDown(true);
            try { RobotBody.use(player,hit,InteractionHand.MAIN_HAND); }
            finally { player.setShiftKeyDown(crouching); }
            if (stable(pos)) { supports.add(pos.immutable()); return true; }
            var changed=WorldAccess.state(world,pos);
            if (changed==null || !changed.isAir()) return false;
            slot=player.getInventory().getSelectedSlot();
        }
        return false;
    }

    private Receipt pillarTick() {
        if (++moveTicks>STEP_TICKS || !player.blockPosition().atY(step.from.getY()).equals(step.from))
            return reject("DROP_PILLAR_STALLED");
        if (player.getY()>step.to.getY()+.03 && place(step.support)) { body.stop(); moveTicks=0; return null; }
        if (player.onGround() && supportSlot(step.support)<0) return reject("DROP_NO_SUPPORT_BLOCKS");
        body.input(0,0,false,false,true,false,false);
        return null;
    }

    private Receipt breakTick() {
        var result=breaking.tick();
        if (result==null) return null;
        breaking.cancel();
        breaking=null;
        if (result.state().equals("verified") && result.evidence() instanceof java.util.Map<?,?> evidence
                && Integer.valueOf(1).equals(evidence.get("brokenCount"))) { opened.add(opening); return null; }
        return reject(result.code());
    }

    private Receipt walkTick() {
        var result=walk.tick();
        if (result==null && ++moveTicks<=STEP_TICKS) return null;
        walk.cancel();
        walk=null;
        if (result!=null && result.state().equals("verified")) { completeStep(); return null; }
        return reject(result==null?"DROP_RECOVERY_STEP_TIMEOUT":result.code());
    }

    private void completeStep() { steps++; step=null; moveTicks=0; }

    private Receipt reject(String code) {
        if (step!=null) rejected.add(step);
        obstruction=code;
        step=null;
        moveTicks=0;
        body.stop();
        return null;
    }

    static boolean withinReach(ServerPlayer player,Vec3 feet,ItemEntity item) {
        return player.getDimensions(player.getPose()).makeBoundingBox(feet).inflate(1,.5,1).intersects(item.getBoundingBox());
    }

    static Vec3 eye(ServerPlayer player,BlockPos feet) { return Vec3.atBottomCenterOf(feet).add(0,player.getEyeHeight(),0); }

    private static BlockPos ray(ServerLevel world,ServerPlayer player,Vec3 from,Vec3 to) {
        if (!WorldAccess.loadedRay(world,from,to)) return BlockPos.containing(to);
        var hit=world.clip(new ClipContext(from,to,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,player));
        return hit.getType()==HitResult.Type.BLOCK?hit.getBlockPos():null;
    }

    static boolean visibleFrom(ServerLevel world,ServerPlayer player,BlockPos feet,ItemEntity item) {
        return withinReach(player,Vec3.atBottomCenterOf(feet),item) && ray(world,player,eye(player,feet),item.getEyePosition())==null;
    }

    @Override public void cancel() {
        if (walk!=null) walk.cancel();
        if (breaking!=null) breaking.cancel();
        body.stop();
    }
}
