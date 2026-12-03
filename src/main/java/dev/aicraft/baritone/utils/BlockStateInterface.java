package dev.aicraft.baritone.utils;

import dev.aicraft.baritone.api.utils.IPlayerContext;
import dev.aicraft.baritone.utils.pathing.BetterWorldBorder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** Live reads on the server thread. Missing data is impenetrable to the pathfinder. */
public final class BlockStateInterface {
    private static final BlockState UNAVAILABLE = Blocks.BARRIER.defaultBlockState();
    final ServerLevel world;
    public final BlockPos.MutableBlockPos isPassableBlockPos = new BlockPos.MutableBlockPos();
    public final BlockGetter access = new BlockStateInterfaceAccessWrapper(this);
    public final BetterWorldBorder worldBorder;
    private LevelChunk previous;
    private long previousTick = Long.MIN_VALUE;

    public BlockStateInterface(IPlayerContext ctx) { this(ctx.world()); }
    public BlockStateInterface(IPlayerContext ctx, boolean threaded) {
        this(ctx);
        if (threaded) throw new IllegalArgumentException("Server path reads are confined to the game thread");
    }
    public BlockStateInterface(ServerLevel world) {
        this.world = world;
        this.worldBorder = new BetterWorldBorder(world.getWorldBorder());
    }

    public boolean worldContainsLoadedChunk(int blockX, int blockZ) { return chunk(blockX, blockZ) != null; }
    public boolean isLoaded(int x, int z) { return worldContainsLoadedChunk(x, z); }

    private LevelChunk chunk(int x, int z) {
        long tick = world.getGameTime();
        int cx = x >> 4, cz = z >> 4;
        if (previousTick != tick || previous == null || previous.getPos().x() != cx || previous.getPos().z() != cz) {
            previousTick = tick;
            previous = world.getChunkSource().getChunkNow(cx, cz);
        }
        return previous;
    }

    public static Block getBlock(IPlayerContext ctx, BlockPos pos) { return get(ctx, pos).getBlock(); }
    public static BlockState get(IPlayerContext ctx, BlockPos pos) {
        return new BlockStateInterface(ctx).get0(pos);
    }
    public BlockState get0(BlockPos pos) { return get0(pos.getX(), pos.getY(), pos.getZ()); }
    public BlockState get0(int x, int y, int z) {
        int sectionY = y - world.getMinY();
        if (sectionY < 0 || sectionY >= world.getHeight()) return Blocks.VOID_AIR.defaultBlockState();
        var chunk = chunk(x, z);
        if (chunk == null) return UNAVAILABLE;
        return chunk.getSections()[sectionY >> 4].getBlockState(x & 15, y & 15, z & 15);
    }
}
