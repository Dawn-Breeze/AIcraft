package dev.aicraft.v1;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AICraft implements ModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("aicraft");
    static final Gson JSON = new Gson();
    private final Map<MinecraftServer, Partner> partners = new IdentityHashMap<>();

    static AICraft instance;
    static Partner partner(MinecraftServer server){
        return instance==null?null:instance.partners.get(server);
    }
    static Partner partner(ServerPlayer player){
        return instance==null?null:instance.partners.get(player.level().getServer());
    }
    Partner localPartner(ServerPlayer owner) {
        if (!allowed(owner)) throw new IllegalArgumentException("LOCAL_WORLD_OWNER_REQUIRED");
        var partner = partners.get(owner.level().getServer());
        if (partner == null) throw new IllegalStateException("PARTNER_UNAVAILABLE");
        return partner;
    }

    @Override public void onInitialize() {
        instance=this;
        WikiArchive.preload();
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, player, type) -> {
            String text = message.signedContent();
            if (!text.startsWith("@") || !allowed(player)) return true;
            player.level().getServer().execute(() -> {
                if (allowed(player)) {
                    player.sendSystemMessage(Component.literal("[你] " + text));
                    run(player, partner -> partner.say(player, mention(text)));
                }
            });
            return false;
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            MachineRecording.tick(server);
            var partner = partners.get(server);
            if (partner == null) return;
            if (server.isPublished()) { partners.remove(server); partner.close(); }
            else partner.tick();
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (server.isSingleplayer() && !server.isPublished()) partners.computeIfAbsent(server, Partner::new);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            MachineRecording.clear();
            var partner = partners.remove(server);
            if (partner != null) partner.close();
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((victim,source)->{
            if(source.getEntity() instanceof ServerPlayer actor){
                var owner=partner(actor);
                if(owner!=null&&owner.owns(actor))owner.recordDefeat(actor,victim);
            }
        });
        PlayerBlockBreakEvents.BEFORE.register((level,player,pos,state,entity)->{
            if(!(player instanceof ServerPlayer actor))return true;
            var owner=partners.get(actor.level().getServer());
            return owner==null||!owner.owns(actor)||!WorldGuard.denyBreak(actor,pos);
        });
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer actor) {
                var partner = partners.get(actor.level().getServer());
                if (partner != null) {
                    WorldGuard.forgetPlacement(actor,pos);
                    partner.recordBreak(actor,pos,WorldAccess.id(state));
                }
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, selection) -> {
            var commands=new AICraftCommands(registry,
                    source -> commandVisible(source) ? partners.get(source.getServer()) : null,
                    (source,group,input) -> command(source,(p,owner) -> {
                        if (group.equals("machine")) p.machines(owner,input);
                        else p.checkpoints(owner,input);
                    }));
            dispatcher.register(Commands.literal("aicraft")
                .requires(AICraft::commandVisible)
                .executes(ctx -> command(ctx.getSource(), Partner::status))
                .then(Commands.literal("ui").executes(ctx -> command(ctx.getSource(), (partner,player) -> ControlScreen.open())))
                .then(Commands.literal("projects").executes(ctx -> command(ctx.getSource(), (partner,player) -> ProjectScreen.open())))
                .then(Commands.literal("spawn").executes(ctx -> command(ctx.getSource(), Partner::spawn)))
                .then(Commands.literal("status").executes(ctx -> command(ctx.getSource(), Partner::status)))
                .then(Commands.literal("quickshulker").executes(ctx -> command(ctx.getSource(),Partner::portableStatus))
                        .then(Commands.literal("status").executes(ctx -> command(ctx.getSource(),Partner::portableStatus)))
                        .then(Commands.literal("on").executes(ctx -> command(ctx.getSource(),(partner,player) -> partner.portableEnabled(player,true))))
                        .then(Commands.literal("off").executes(ctx -> command(ctx.getSource(),(partner,player) -> partner.portableEnabled(player,false))))
                        .then(Commands.literal("bind").then(portableBinding("shulker")).then(portableBinding("ender")))
                        .then(Commands.literal("release").then(portableRelease("shulker")).then(portableRelease("ender"))))
                .then(Commands.literal("tasks").executes(ctx -> command(ctx.getSource(), Partner::tasks))
                        .then(Commands.literal("reply").then(Commands.argument("id",StringArgumentType.word())
                                .suggests(commands.tasks(false))
                                .then(Commands.argument("text",StringArgumentType.greedyString())
                                        .executes(ctx -> command(ctx.getSource(),(partner,player) -> partner.replyTask(player,
                                                StringArgumentType.getString(ctx,"id"),StringArgumentType.getString(ctx,"text")))))))
                        .then(Commands.literal("promote").then(Commands.argument("id",StringArgumentType.word())
                                .suggests(commands.tasks(true))
                                .executes(ctx -> command(ctx.getSource(),(partner,player) ->
                                        partner.promoteTask(StringArgumentType.getString(ctx,"id"))))))
                        .then(Commands.literal("remove").then(Commands.argument("id",StringArgumentType.word())
                                .suggests(commands.tasks(false))
                                .executes(ctx -> command(ctx.getSource(),(partner,player) ->
                                        partner.removeTask(StringArgumentType.getString(ctx,"id")))))))
                .then(Commands.literal("queue").then(Commands.argument("goal", StringArgumentType.greedyString())
                        .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.enqueue(owner,StringArgumentType.getString(ctx,"goal"),false)))))
                .then(Commands.literal("urgent").then(Commands.argument("goal", StringArgumentType.greedyString())
                        .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.enqueue(owner,StringArgumentType.getString(ctx,"goal"),true)))))
                .then(Commands.literal("stop").executes(ctx -> command(ctx.getSource(), Partner::stop)))
                .then(Commands.literal("transfer")
                        .then(Commands.literal("amount").then(Commands.argument("amount",IntegerArgumentType.integer(1,TransferWork.MAX_AMOUNT))
                                .executes(ctx -> command(ctx.getSource(),(partner,player) ->
                                        partner.transferAmount(player,IntegerArgumentType.getInteger(ctx,"amount"))))))
                        .then(Commands.literal("to").then(Commands.argument("pos",BlockPosArgument.blockPos())
                                .executes(ctx -> command(ctx.getSource(),(partner,player) ->
                                        partner.transferDestination(player,BlockPosArgument.getBlockPos(ctx,"pos"))))
                                .then(Commands.argument("dimension",DimensionArgument.dimension())
                                        .executes(ctx -> {
                                            var level=DimensionArgument.getDimension(ctx,"dimension");
                                            return command(ctx.getSource(),(partner,player) -> partner.transferDestination(player,
                                                    BlockPosArgument.getBlockPos(ctx,"pos"),level));
                                        })))))
                .then(Commands.literal("new").then(Commands.argument("goal", StringArgumentType.greedyString())
                        .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.newGoal(owner, StringArgumentType.getString(ctx,"goal"))))))
                .then(Commands.literal("resume").executes(ctx -> command(ctx.getSource(), Partner::resume))
                        .then(Commands.argument("goal", StringArgumentType.word()).suggests(commands.tasks(false)).executes(ctx -> command(ctx.getSource(),
                                (p, owner) -> p.resume(owner, StringArgumentType.getString(ctx, "goal"))))))
                .then(Commands.literal("terms").then(Commands.argument("text", StringArgumentType.greedyString())
                        .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.terms(owner, StringArgumentType.getString(ctx, "text"))))))
                .then(Commands.literal("dismiss").executes(ctx -> command(ctx.getSource(), Partner::dismiss)))
                .then(Commands.literal("learn").executes(ctx -> command(ctx.getSource(), Partner::learn)))
                .then(Commands.literal("teach").then(Commands.argument("lesson",StringArgumentType.greedyString()).executes(
                        ctx -> command(ctx.getSource(),(partner,owner) -> partner.teach(owner,StringArgumentType.getString(ctx,"lesson"))))))
                .then(Commands.literal("skills").executes(ctx -> command(ctx.getSource(), Partner::skills)))
                .then(commands.checkpoints())
                .then(commands.machines())
                .then(Commands.literal("config").executes(ctx -> configure(ctx.getSource())))
                .then(Commands.literal("do")
                    .then(Commands.argument("tool", StringArgumentType.word())
                        .suggests(commands.tools())
                        .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.direct(owner,
                                StringArgumentType.getString(ctx, "tool"), new JsonObject())))
                        .then(Commands.argument("json", StringArgumentType.greedyString())
                            .executes(ctx -> command(ctx.getSource(), (p, owner) -> p.direct(owner,
                                    StringArgumentType.getString(ctx, "tool"),
                                    object(StringArgumentType.getString(ctx, "json")))))))));
        });
    }

    private static JsonObject object(String input) {
        try { return JsonParser.parseString(input).getAsJsonObject(); }
        catch (RuntimeException e) { throw new IllegalArgumentException("EXPECTED_JSON_OBJECT"); }
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> portableBinding(String pocket) {
        return Commands.literal(pocket).then(Commands.argument("slot",IntegerArgumentType.integer(0,PortableStorage.PACK_SIZE-1))
                .executes(ctx -> command(ctx.getSource(),(partner,player) -> partner.portableBind(player,
                        PortableStorage.Pocket.parse(pocket),IntegerArgumentType.getInteger(ctx,"slot")))));
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> portableRelease(String pocket) {
        return Commands.literal(pocket).executes(ctx -> command(ctx.getSource(),(partner,player) ->
                partner.portableRelease(player,PortableStorage.Pocket.parse(pocket))));
    }

    private static String mention(String text) {
        String message = text.substring(1).stripLeading();
        for (String name : new String[] {RobotLook.label(),RobotBody.NAME, "机器人"}) {
            if (message.equalsIgnoreCase(name)) return "";
            if (message.regionMatches(true, 0, name + " ", 0, name.length() + 1)) return message.substring(name.length()).strip();
        }
        return message;
    }

    private static boolean commandVisible(CommandSourceStack source) {
        // Vanilla sends the command tree before adding the joining player to PlayerList.
        return source.getEntity() instanceof ServerPlayer player && isLocalOwner(source.getServer(), player);
    }

    private static boolean allowed(ServerPlayer player) {
        var server = player.level().getServer();
        return isLocalOwner(server, player)
                && server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static boolean isLocalOwner(MinecraftServer server, ServerPlayer player) {
        return server.isSingleplayer() && !server.isPublished() && server.isSingleplayerOwner(player.nameAndId());
    }

    private static int configure(CommandSourceStack source) {
        if (!(source.getEntity() instanceof ServerPlayer player) || !allowed(player)) return 0;
        if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
            ModelSettings.open();
        } else {
            reply(player, "请将当前模型提供商的 API 密钥单独写在 " + Model.keyFile() + " 的第一行。");
        }
        return 1;
    }

    private interface Action { void run(Partner partner, ServerPlayer player); }

    private int command(CommandSourceStack source, Action action) {
        if (!(source.getEntity() instanceof ServerPlayer player) || !allowed(player)) return 0;
        return run(player, partner -> action.run(partner, player));
    }

    private int run(ServerPlayer owner, java.util.function.Consumer<Partner> action) {
        try {
            action.accept(partners.computeIfAbsent(owner.level().getServer(), Partner::new));
            return 1;
        } catch (IllegalArgumentException | IllegalStateException e) {
            reply(owner, e.getMessage());
            return 0;
        } catch (RuntimeException e) {
            LOG.error("event=partner_command_failed", e);
            reply(owner, "执行失败，请查看 latest.log。");
            return 0;
        }
    }

    static void reply(ServerPlayer player, String text) {
        if (player == null || text == null) return;
        for (int from = 0; from < text.length();) {
            int to = Math.min(from + 320, text.length());
            if (to < text.length() && Character.isHighSurrogate(text.charAt(to - 1))) to--;
            player.sendSystemMessage(Component.literal("["+RobotLook.label()+"] " + text.substring(from, to)));
            from = to;
        }
    }
}
