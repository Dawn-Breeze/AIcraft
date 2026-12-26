package dev.aicraft.v1;

import com.mojang.authlib.GameProfile;
import dev.aicraft.baritone.Baritone;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** An independent player slot. A vanilla respawn may replace its entity without replacing its controller. */
final class RobotBody implements Baritone.Actuator {
    static final String NAME = "LocalWorkerV1";
    // Negative scans are body-local hints only. Re-check the loaded palette before every reuse.
    final java.util.LinkedHashMap<String,Long> emptyBands=new java.util.LinkedHashMap<>();
    private final MinecraftServer server;
    private final UUID id;
    private final MemoryConnection wire;
    private final PortableStorage portableStorage;
    private final IntPredicate cargoSlot;
    private final FlightGear flightGear=new FlightGear();
    private final ExcavationPassages excavationPassages;
    private final ThreatMonitor threatMonitor=new ThreatMonitor();
    private ServerPlayer player;
    private PortalTransit.Arrival latestPortal;
    private float forward, strafe;
    private boolean sprint, sneak, jump, attack, use;
    private BlockPos attackTarget;
    private BlockPos mining;
    private Direction miningFace;
    private BlockState miningState;
    final MiningFeedback miningFeedback = new MiningFeedback();
    private float miningProgress;
    private boolean miningFinished;
    private int deathTicks, nextUse, generation;
    private long blockBreaks;
    private BlockPos lastBroken;

    static RobotBody spawn(ServerPlayer owner,PortableStorage portableStorage,IntPredicate cargoSlot,RouteBook routes) {
        var server = owner.level().getServer();
        var id = UUID.nameUUIDFromBytes(("aicraft:v1:" + owner.getUUID()).getBytes(StandardCharsets.UTF_8));
        if (server.getPlayerList().getPlayerByName(NAME) != null || server.getPlayerList().getPlayer(id) != null) {
            throw new IllegalStateException("BOT_IDENTITY_IN_USE");
        }
        var level = owner.level();
        RobotLook.actor=id;
        var profile = new GameProfile(id, NAME);
        var actor = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        Vec3 position = null;
        float yaw = owner.getYRot(), pitch = 0;
        var saved = server.getPlayerList().loadPlayerData(actor.nameAndId());
        if (saved.isPresent()) {
            try (var reporter = new ProblemReporter.ScopedCollector(actor.problemPath(), AICraft.LOG)) {
                actor.load(TagValueInput.create(reporter, actor.registryAccess(), saved.get()));
            }
            var savedLevel = saved.get().getString("Dimension").filter(value->!value.isBlank())
                    .map(value->MachineFiles.level(server,value)).orElse(null);
            var savedFeet=actor.blockPosition();
            if (savedLevel!=null && actor.isAlive() && savedLevel.getWorldBorder().isWithinBounds(savedFeet)
                    && !savedLevel.isOutsideBuildHeight(savedFeet)) {
                savedLevel.getChunk(savedFeet.getX()>>4,savedFeet.getZ()>>4);
                if (WorldAccess.spawnClear(savedLevel,actor,actor.position())) position=actor.position();
                else {
                    var nearby=WorldAccess.spawnPosition(savedLevel,actor,savedFeet,false);
                    if (nearby!=null) position=Vec3.atBottomCenterOf(nearby);
                }
                if (position!=null) {
                    level=savedLevel;
                    yaw=actor.getYRot();
                    pitch=actor.getXRot();
                }
            }
            if (!actor.isAlive()) actor.setHealth(actor.getMaxHealth());
        }
        if (position==null) {
            var start=WorldAccess.spawnPosition(level,actor,owner.blockPosition(),true);
            if (start==null) throw new IllegalStateException("NO_STANDABLE_SPAWN");
            position=Vec3.atBottomCenterOf(start);
        }
        actor.snapTo(position, yaw, pitch);
        var wire = new MemoryConnection();
        try {
            server.getPlayerList().placeNewPlayer(wire, actor, CommonListenerCookie.createInitial(profile, false));
            actor.setGameMode(GameType.SURVIVAL);
            actor.stopRiding();
            actor.getAbilities().flying = false;
            actor.teleportTo(level, position.x, position.y, position.z, Set.of(), yaw, pitch, true);
            wire.acknowledge(actor);
            actor.setOnGround(actor.getY()==actor.blockPosition().getY() && WorldAccess.spawnClear(level,actor,actor.position()));
            return new RobotBody(server, actor, wire, portableStorage,cargoSlot,routes);
        } catch (RuntimeException error) {
            if (server.getPlayerList().getPlayer(id) == actor) server.getPlayerList().remove(actor);
            wire.close();
            throw error;
        }
    }

    private RobotBody(MinecraftServer server, ServerPlayer player, MemoryConnection wire,PortableStorage portableStorage,
                      IntPredicate cargoSlot,RouteBook routes) {
        this.server = server;
        this.id = player.getUUID();
        this.player = player;
        this.wire = wire;
        this.portableStorage = portableStorage;
        this.cargoSlot=cargoSlot;
        excavationPassages=new ExcavationPassages(routes);
        ((PortableCarrier)player.getInventory()).aicraft$portableStorage(portableStorage);
        PortalTransit.track(player);
    }

    ServerPlayer player() { return player; }
    IntPredicate cargoSlot() { return cargoSlot; }
    // Only the currently executing job owns the change log, including nested work.
    OperationLog operations;
    private ElytraPilot recovery;
    private RouteChunkWindow recoveryChunks;
    boolean landing(){return recovery!=null;}
    void handoff(ElytraPilot pilot,String reason){
        if(recovery!=null||!online()||!player.isAlive()||player.isInWater()
                ||player.onGround()&&!player.isFallFlying()&&player.getDeltaMovement().horizontalDistance()<=.12)return;
        recovery=pilot!=null?pilot:new ElytraPilot(this,player.blockPosition());
        recovery.recover(reason);
        recoveryChunks=new RouteChunkWindow(player.level());
        stop();
    }
    void endLanding(){
        if(recoveryChunks!=null)recoveryChunks.close();
        recoveryChunks=null;
        recovery=null;
    }
    String land(){
        if(!online()){endLanding();return "BODY_UNAVAILABLE";}
        if(!recovery.controls(player)){endLanding();return "BODY_CHANGED";}
        var chunks=new java.util.LinkedHashSet<net.minecraft.world.level.ChunkPos>();
        RouteChunkWindow.area(chunks,player.blockPosition(),1);
        RouteChunkWindow.strip(chunks,player.position(),player.position().add(player.getDeltaMovement().scale(16)),6);
        recoveryChunks.update(chunks,6);
        String status=recovery.cleanupTick();
        if(status!=null)endLanding();
        return status;
    }
    Object landingProgress(){return recovery.progress();}
    FlightGear flightGear() { return flightGear; }
    ExcavationPassages excavationPassages() { return excavationPassages; }
    ThreatMonitor threatMonitor() { return threatMonitor; }
    PortalTransit.Arrival latestPortal() { return latestPortal; }
    PortalTransit.Arrival capturePortal() {
        var arrival=PortalTransit.take(player);
        if (arrival!=null) latestPortal=arrival;
        return arrival;
    }
    int generation() { return generation; }
    long blockBreaks() { return blockBreaks; }
    BlockPos lastBroken() { return lastBroken; }
    void recordBreak(BlockPos pos) { blockBreaks++; lastBroken = pos.immutable(); }
    boolean online() { return wire.isConnected() && server.getPlayerList().getPlayer(id) == player && !player.isRemoved(); }

    void tick() {
        var current = server.getPlayerList().getPlayer(id);
        if (current == null || !wire.isConnected()) return;
        if (current != player) {
            ((PortableCarrier)player.getInventory()).aicraft$portableStorage(null);
            player = current;
            flightGear.reset();
            ((PortableCarrier)player.getInventory()).aicraft$portableStorage(portableStorage);
            PortalTransit.track(player);
            latestPortal=null;
            generation++;
            deathTicks = 0;
            mining = null;
            AICraft.LOG.info("event=body_replaced robot={} generation={}", id, generation);
        }
        wire.acknowledge(player);
        if (player.isDeadOrDying()) {
            stop();
            if (++deathTicks == 20) {
                player.connection.handleClientCommand(new ServerboundClientCommandPacket(
                        ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            }
            return;
        }
        deathTicks = 0;
        if (player.isRemoved()) return;
        var position = player.position();
        var dimension = player.level();
        player.setShiftKeyDown(sneak);
        player.setSprinting(sprint && !sneak && (player.getFoodData().getFoodLevel() > 6));
        player.setLastClientInput(new Input(forward > 0, forward < 0, strafe > 0, strafe < 0, jump, sneak, sprint));
        player.zza = forward * (sneak ? .3f : 1f);
        player.xxa = strafe * (sneak ? .3f : 1f);
        player.setJumping(jump);
        player.doTick();
        if (dimension != player.level() || player.isRemoved()) {
            generation++;
            stop();
            return;
        }
        var moved = player.position().subtract(position);
        if (position.y>=dimension.getMinY() && player.getY()<dimension.getMinY()) {
            AICraft.LOG.info("event=body_below_build_height dimension={} feet={}",
                    WorldAccess.dimension(dimension),WorldAccess.coords(player.blockPosition()));
        }
        player.setKnownMovement(moved);
        if (moved.lengthSqr() > 0 || !player.onGround()) {
            player.doCheckFallDamage(moved.x, moved.y, moved.z, player.onGround());
            player.checkMovementStatistics(moved.x, moved.y, moved.z);
        }
        if (moved.lengthSqr() > 0 || server.getTickCount() % 10 == 0) {
            player.connection.resetPosition();
            player.level().getChunkSource().move(player);
        }
        if (!player.isAlive()) return;
        var target = attack || use ? hit(player) : null;
        mine(attack && target != null && (attackTarget == null || attackTarget.equals(target.getBlockPos())) ? target : null);
        if (use && target != null && server.getTickCount() >= nextUse) {
            nextUse = server.getTickCount() + 4;
            use(player, target, InteractionHand.MAIN_HAND);
        }
    }

    void remove() {
        endLanding();
        stop();
        var current = server.getPlayerList().getPlayer(id);
        try {
            if (current != null) {
                if (current.containerMenu != current.inventoryMenu) current.closeContainer();
                ((PortableCarrier)current.getInventory()).aicraft$portableStorage(null);
                server.getPlayerList().remove(current);
            }
        } finally { wire.close(); }
    }

    static BlockHitResult hit(ServerPlayer player) {
        var eye = player.getEyePosition();
        var end = eye.add(player.getViewVector(1f).scale(player.blockInteractionRange()));
        if (!WorldAccess.loadedRay(player.level(), eye, end)) return null;
        var hit = player.level().clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        return hit.getType() == HitResult.Type.BLOCK && WorldAccess.state(player.level(), hit.getBlockPos()) != null ? hit : null;
    }

    static InteractionResult use(ServerPlayer player, BlockHitResult hit, InteractionHand hand) {
        if (MachineAccess.protectedAt(player.level(),hit.getBlockPos()) || MachineAccess.protectedAt(player.level(),hit.getBlockPos().relative(hit.getDirection())) || PortableStorage.reserved(player.getItemInHand(hand)) || !player.level().mayInteract(player, hit.getBlockPos()))
            return InteractionResult.FAIL;
        var result = player.gameMode.useItemOn(player, player.level(), player.getItemInHand(hand), hand, hit);
        if (result.consumesAction()) player.swing(hand, SwingAnimation.DEFAULT, true);
        return result;
    }

    @Override public void look(float yaw, float pitch) {
        player.setYRot(yaw);
        player.setXRot(Math.clamp(pitch, -90f, 90f));
        player.setYHeadRot(yaw);
        player.setYBodyRot(yaw);
    }

    void lookAt(Vec3 target) {
        var delta = target.subtract(player.getEyePosition());
        look((float) (Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90),
                (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalDistance())));
    }

    @Override public void input(float forward, float strafe, boolean sprint, boolean sneak,
                                boolean jump, boolean attack, boolean use) {
        this.forward = forward;
        this.strafe = strafe;
        this.sprint = sprint;
        this.sneak = sneak;
        this.jump = jump;
        this.attack = attack;
        this.use = use;
        attackTarget = null;
        if (!attack) mine(null);
    }

    void holdBreakAt(BlockPos pos) {
        input(0, 0, false, false, false, true, false);
        attackTarget = pos;
    }

    // Add buoyancy without overwriting a horizontal escape or a held button.
    void floatAtSurface(){jump=true;sneak=false;}
    void stop() { input(0, 0, false, false, false, false, false); }

    private void mine(BlockHitResult hit) {
        BlockPos next = hit == null ? null : hit.getBlockPos();
        if (next != null && (MachineAccess.protectedAt(player.level(),next)||!player.level().mayInteract(player, next))) next = null;
        var state = next == null ? null : WorldAccess.state(player.level(), next);
        if (state == null || state.isAir()) next = null;
        if (java.util.Objects.equals(next, mining) && (next == null || state == miningState)) {
            if (next == null || miningFinished) return;
            float step = miningState.getDestroyProgress(player, player.level(), mining);
            miningFeedback.observe(this, miningState, step);
            miningProgress += step;
            if (miningProgress >= 1) {
                miningFinished = true;
                breakAction(Action.STOP_DESTROY_BLOCK);
            }
            return;
        }
        if (mining != null && !miningFinished && player.isAlive() && !player.isRemoved()
                && WorldAccess.state(player.level(), mining) == miningState) {
            breakAction(Action.ABORT_DESTROY_BLOCK);
        }
        mining = next;
        if (next != null) {
            miningFace = hit.getDirection();
            miningState = state;
            miningProgress = state.getDestroyProgress(player, player.level(), next);
            miningFinished = false;
            breakAction(Action.START_DESTROY_BLOCK);
            player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        }
    }

    private void breakAction(Action action) {
        player.gameMode.handleBlockBreakAction(mining, action, miningFace, player.level().getMaxY(), 0);
    }

    /** Runs vanilla protocol setup on an in-memory channel without registering a listening socket. */
    private static final class MemoryConnection extends Connection {
        private static final SocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        private final EmbeddedChannel channel;
        private Integer teleport;
        private boolean loading = true;

        MemoryConnection() {
            super(PacketFlow.SERVERBOUND);
            channel = new EmbeddedChannel(new ChannelInitializer<Channel>() {
                @Override protected void initChannel(Channel channel) {
                    configureInMemoryPipeline(channel.pipeline(), PacketFlow.SERVERBOUND);
                    configurePacketHandler(channel.pipeline());
                }
            });
        }

        @Override public SocketAddress getRemoteAddress() { return LOOPBACK; }

        @Override public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
            if (packet instanceof ClientboundPlayerPositionPacket move) teleport = move.id();
            if (packet instanceof ClientboundRespawnPacket) loading = true;
        }

        void acknowledge(ServerPlayer actor) {
            if (teleport != null) {
                int id = teleport;
                teleport = null;
                actor.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(id,
                        actor.getX(), actor.getY(), actor.getZ(), actor.getYRot(), actor.getXRot()));
            }
            if (loading) {
                loading = false;
                actor.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            }
            if (actor.isChangingDimension()) actor.hasChangedDimension();
        }

        void close() { channel.finishAndReleaseAll(); }
    }
}
