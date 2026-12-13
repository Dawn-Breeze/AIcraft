package dev.aicraft.baritone;

import dev.aicraft.baritone.api.Settings;
import dev.aicraft.baritone.api.utils.IPlayerContext;
import dev.aicraft.baritone.api.utils.Rotation;
import dev.aicraft.baritone.api.utils.input.Input;
import dev.aicraft.baritone.behavior.PathingBehavior;
import dev.aicraft.baritone.utils.BlockStateInterface;
import java.util.EnumSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Connects one ported Baritone session to the server player and its input controller. */
public final class Baritone {
    public interface Actuator {
        void look(float yaw, float pitch);
        void input(float forward, float strafe, boolean sprint, boolean sneak, boolean jump, boolean attack, boolean use);
    }

    private static final Settings SETTINGS = new Settings();
    private final IPlayerContext player;
    public final BlockStateInterface bsi;
    private final PathingBehavior pathing;
    private final Look look = new Look();
    private final InputOverride input = new InputOverride();
    private final Set<BlockPos> protectedBlocks;
    private final BlockPos origin;
    private final Actuator actuator;
    private final java.util.function.Predicate<BlockPos> breakGuard;
    private boolean traversalOnly;

    public Baritone(ServerPlayer actor, Set<BlockPos> protectedBlocks, Actuator actuator,
                    java.util.function.Predicate<BlockPos> breakGuard) {
        this.breakGuard=breakGuard;
        origin = actor.blockPosition();
        player = new IPlayerContext(actor);
        bsi = new BlockStateInterface(player);
        pathing = new PathingBehavior(this);
        this.protectedBlocks = Set.copyOf(protectedBlocks);
        this.actuator = actuator;
    }

    public static Settings settings() { return SETTINGS; }
    public IPlayerContext getPlayerContext() { return player; }
    public PathingBehavior getPathingBehavior() { return pathing; }
    public Look getLookBehavior() { return look; }
    public InputOverride getInputOverrideHandler() { return input; }
    public void traversalOnly(boolean value) { traversalOnly=value; }
    public boolean traversalOnly() { return traversalOnly; }

    public boolean allowsPathPosition(int x, int z) {
        long dx = x - (long) origin.getX(), dz = z - (long) origin.getZ();
        return dx * dx + dz * dz <= 320L * 320L;
    }

    public boolean mayModify(BlockPos pos) {
        return !traversalOnly && !dev.aicraft.v1.MachineAccess.protectedAt(player.world(),pos) && bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
                && !isProtectedEndpoint(pos)
                && player.world().mayInteract(player.player(), pos)
                && !player.player().blockActionRestricted(player.world(), pos, player.player().gameMode.getGameModeForPlayer());
    }

    public boolean mayBreak(BlockPos pos) {
        return mayModify(pos) && breakGuard.test(pos);
    }

    private boolean isProtectedEndpoint(BlockPos pos) {
        if (protectedBlocks.isEmpty()) return false;
        if (protectedBlocks.contains(pos)) return true;
        var state = bsi.get0(pos);
        return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && protectedBlocks.contains(pos.relative(ChestBlock.getConnectedDirection(state)));
    }

    public void stop() {
        input.clearAllKeys();
        input.apply(false);
    }

    public final class Look {
        public void updateTarget(Rotation value, boolean force) {
            actuator.look(value.getYaw(), value.getPitch());
        }
    }

    public final class InputOverride {
        private final EnumSet<Input> keys = EnumSet.noneOf(Input.class);
        private final BlockBreakHelper breaker = new BlockBreakHelper();
        public void clearAllKeys() { keys.clear(); }
        public void setInputForceState(Input key, boolean value) {
            if (value) keys.add(key);
            else keys.remove(key);
        }
        public boolean isInputForcedDown(Input key) { return keys.contains(key); }
        public BlockBreakHelper getBlockBreakHelper() { return breaker; }

        public void apply(boolean sprint) {
            boolean sneaking = keys.contains(Input.SNEAK);
            boolean hit = keys.contains(Input.CLICK_LEFT) && player.getSelectedBlock().filter(Baritone.this::mayBreak).isPresent();
            boolean right = keys.contains(Input.CLICK_RIGHT) && player.getSelectedBlock()
                    .filter(pos -> bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())).isPresent();
            actuator.input(axis(Input.MOVE_FORWARD, Input.MOVE_BACK), axis(Input.MOVE_LEFT, Input.MOVE_RIGHT),
                    sprint && !sneaking, sneaking, keys.contains(Input.JUMP), hit, right);
        }

        private int axis(Input positive, Input negative) {
            return (keys.contains(positive) ? 1 : 0) - (keys.contains(negative) ? 1 : 0);
        }

        public final class BlockBreakHelper {
            public void stopBreakingBlock() {
                keys.remove(Input.CLICK_LEFT);
            }
        }
    }
}
