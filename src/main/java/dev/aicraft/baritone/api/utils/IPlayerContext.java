package dev.aicraft.baritone.api.utils;

import dev.aicraft.baritone.utils.BlockStateInterface;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Server-side player state for the Baritone port. */
public record IPlayerContext(ServerPlayer player) {
    public ServerLevel world() { return player.level(); }
    public double blockReachDistance() { return player.blockInteractionRange(); }

    public BetterBlockPos playerFeet() { return navigationFeet(world(), player.position()); }

    public static BetterBlockPos navigationFeet(ServerLevel world, Vec3 position) {
        var feet = new BetterBlockPos(position.x, position.y + 0.1251, position.z);
        return new BlockStateInterface(world).get0(feet).getBlock() instanceof SlabBlock ? feet.above() : feet;
    }

    public Vec3 playerHead() { return player.getEyePosition(); }
    public Rotation playerRotations() { return new Rotation(player.getYRot(), player.getXRot()); }
    public HitResult objectMouseOver() { return RayTraceUtils.rayTraceTowards(player, playerRotations(), blockReachDistance()); }
    public Optional<BlockPos> getSelectedBlock() {
        return objectMouseOver() instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                ? Optional.of(hit.getBlockPos()) : Optional.empty();
    }
    public boolean isLookingAt(BlockPos pos) { return getSelectedBlock().filter(pos::equals).isPresent(); }
}
