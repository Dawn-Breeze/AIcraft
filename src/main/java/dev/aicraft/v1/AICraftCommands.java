package dev.aicraft.v1;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.network.chat.Component;

/** Native command branches, backed by the same persisted rules as manual entry. */
final class AICraftCommands {
    @FunctionalInterface
    interface Execute { int run(CommandSourceStack source,String group,String input); }

    private final CommandBuildContext registries;
    private final Function<CommandSourceStack,Partner> partner;
    private final Execute execute;

    AICraftCommands(CommandBuildContext registries,Function<CommandSourceStack,Partner> partner,Execute execute) {
        this.registries=registries;
        this.partner=partner;
        this.execute=execute;
    }

    LiteralArgumentBuilder<CommandSourceStack> checkpoints() {
        var root=Commands.literal("checkpoint").executes(this::checkpoint);
        root.then(Commands.literal("list").executes(this::checkpoint));
        for (String action : List.of("show","status","pin","unpin","remove")) {
            root.then(Commands.literal(action).then(checkpointId("checkpointId").executes(this::checkpoint)));
        }
        for (String action : List.of("add","set")) {
            var id=action.equals("set") ? checkpointId("checkpointId") : word("checkpointId");
            var block=coordinates("position");
            var areaEnd=coordinates("areaEnd");
            for (boolean remain : new boolean[]{false,true}) {
                String mode=remain?"remain":"once";
                block.then(Commands.literal(mode)
                        .then(entityRule(remain))
                        .then(window(predicate("pattern"),remain,this::checkpoint))
                        .then(Commands.literal("not").then(window(predicate("pattern"),remain,this::checkpoint))));
                areaEnd.then(Commands.literal(mode).then(entityRule(remain)));
            }
            block.then(Commands.literal("change").then(changeRule()));
            id.then(Commands.literal("block").then(block));
            id.then(Commands.literal("area").then(coordinates("areaStart").then(areaEnd)));
            root.then(Commands.literal(action).then(id));
        }
        return root;
    }

    private ArgumentBuilder<CommandSourceStack,?> entityRule(boolean remain) {
        return Commands.literal("entity").then(Commands.argument("entityRule",StringArgumentType.greedyString())
                .suggests((ctx,builder) -> entitySuggestions(builder,remain)).executes(this::checkpoint));
    }

    private static CompletableFuture<Suggestions> entitySuggestions(SuggestionsBuilder builder,boolean remain) {
        var reader=new StringReader(builder.getInput());
        reader.setCursor(builder.getStart());
        var parser=new EntitySelectorParser(reader,true);
        try {
            parser.parse();
            if (reader.canRead() && Character.isWhitespace(reader.peek())) {
                var rest=reader.getRemaining();
                String stripped=rest.strip();
                int fields=stripped.isEmpty()?0:stripped.split("\\s+").length;
                int cursor=builder.getInput().length();
                while (cursor>reader.getCursor() && !Character.isWhitespace(builder.getInput().charAt(cursor-1))) cursor--;
                boolean atSpace=cursor==builder.getInput().length();
                int index=atSpace?fields:fields-1;
                if (index>=0 && index<(remain?3:2)) return tickSuggestions(builder.createOffset(cursor));
                return Suggestions.empty();
            }
        } catch (CommandSyntaxException incomplete) {
            // Vanilla retains the suggestions for its last incomplete selector option.
        }
        var choices=parser.fillSuggestions(builder,ignored -> {});
        if (builder.getRemaining().isEmpty() || "@e".startsWith(builder.getRemainingLowerCase())) builder.suggest("@e");
        return choices.thenApply(result -> Suggestions.merge(builder.getInput(),List.of(result,builder.build())));
    }

    private ArgumentBuilder<CommandSourceStack,?> changeRule() {
        var only=ticks("duration").executes(this::checkpoint);
        var interval=ticks("interval").executes(this::checkpoint);
        var hold=ticks("activation").executes(this::checkpoint);
        hold.then(transition());
        interval.then(hold).then(transition());
        only.then(interval).then(transition());
        return only;
    }

    private LiteralArgumentBuilder<CommandSourceStack> transition() {
        return Commands.literal("from").then(predicate("previous").then(Commands.literal("to")
                .then(predicate("next").executes(this::checkpoint))));
    }

    private static <T extends ArgumentBuilder<CommandSourceStack,T>> T window(T root,boolean remain,Command<CommandSourceStack> action) {
        var frequency=ticks("interval").executes(action).then(ticks("activation").executes(action));
        if (remain) return root.then(ticks("duration").executes(action).then(frequency));
        return root.executes(action).then(frequency);
    }

    LiteralArgumentBuilder<CommandSourceStack> machines() {
        var root=Commands.literal("machine").executes(this::machine);
        root.then(Commands.literal("list").executes(this::machine).then(Commands.argument("query",StringArgumentType.greedyString())
                .suggests((ctx,builder) -> labelSuggestions(data(ctx,Partner::machineSuggestions),builder)).executes(this::machine)));
        root.then(Commands.literal("add").then(word("machineId").then(Commands.argument("displayName",StringArgumentType.greedyString())
                .executes(this::machine)).executes(this::machine)));
        for (String action : List.of("show","status","start","stop","stock","remove")) {
            root.then(Commands.literal(action).then(Commands.argument("target",StringArgumentType.greedyString())
                    .suggests((ctx,builder) -> labelSuggestions(data(ctx,Partner::machineSuggestions),builder)).executes(this::machine)));
        }
        root.then(Commands.literal("ask").then(machineId().then(Commands.literal("supplies").executes(this::machine))
                .then(Commands.literal("products").executes(this::machine))));
        root.then(Commands.literal("alert").then(machineId().then(Commands.literal("stop").executes(this::machine))
                .then(Commands.literal("ignore").executes(this::machine).then(text("note").executes(this::machine)))
                .then(Commands.literal("handoff").then(text("description").executes(this::machine)))));
        var options=machineId();
        options.then(Commands.literal("name").then(text("displayName").executes(this::machine)));
        options.then(Commands.literal("anchor").then(coordinates("position").executes(this::machine)));
        options.then(Commands.literal("dimension").then(Commands.argument("dimension",net.minecraft.commands.arguments.IdentifierArgument.id())
                .suggests((ctx,builder) -> SharedSuggestionProvider.suggestResource(ctx.getSource().levels().stream().map(key->key.identifier()),builder))
                .executes(this::machine)));
        for (String option : List.of("delay","normal_timeout")) {
            options.then(Commands.literal(option).then(Commands.argument("ticks",IntegerArgumentType.integer(0,72000))
                    .suggests((ctx,builder) -> SharedSuggestionProvider.suggest(List.of("0","20","100","200","400","1200"),builder))
                    .executes(this::machine)));
        }
        options.then(Commands.literal("on").then(steps()).then(Commands.literal("clear").executes(this::machine)));
        options.then(Commands.literal("off").then(steps()).then(Commands.literal("clear").executes(this::machine)));
        options.then(region("supplies",true));
        options.then(region("products",false));
        var bind=Commands.literal("add");
        for (String role : List.of("running","normal","error")) {
            bind.then(Commands.literal(role).then(checkpointId("checkpointId").executes(this::machine)));
        }
        options.then(Commands.literal("checkpoint").then(bind).then(Commands.literal("remove")
                .then(word("checkpointId").suggests((ctx,builder) -> labelSuggestions(data(ctx,p -> p.boundCheckpointSuggestions(
                        StringArgumentType.getString(ctx,"machineId"))),builder)).executes(this::machine))));
        return root.then(Commands.literal("set").then(options));
    }

    private LiteralArgumentBuilder<CommandSourceStack> steps() {
        return Commands.literal("add")
                .then(Commands.literal("wait").then(ticks("ticks").executes(this::machine)))
                .then(Commands.literal("button").then(coordinates("position").executes(this::machine)))
                .then(Commands.literal("lever").then(Commands.literal("on").then(coordinates("position").executes(this::machine)))
                        .then(Commands.literal("off").then(coordinates("position").executes(this::machine))))
                .then(Commands.literal("command").then(text("playerCommand").suggests(AICraftCommands::playerCommandSuggestions)
                        .executes(this::machine)));
    }

    private static CompletableFuture<Suggestions> playerCommandSuggestions(CommandContext<CommandSourceStack> ctx,SuggestionsBuilder builder) {
        var dispatcher=ctx.getSource().getServer().getCommands().getDispatcher();
        if (dispatcher.getRoot().getChild("player")==null) return Suggestions.empty();
        String input=builder.getRemaining();
        if (!input.startsWith("/player ")) return SharedSuggestionProvider.suggest(List.of("/player "),builder);
        var parsed=dispatcher.parse(input.substring(1),ctx.getSource());
        int offset=builder.getStart()+1;
        return dispatcher.getCompletionSuggestions(parsed).thenApply(result -> Suggestions.create(builder.getInput(),
                result.getList().stream().map(suggestion -> new Suggestion(
                        StringRange.between(offset+suggestion.getRange().getStart(),offset+suggestion.getRange().getEnd()),
                        suggestion.getText(),suggestion.getTooltip())).toList()));
    }

    private LiteralArgumentBuilder<CommandSourceStack> region(String id,boolean requiresItem) {
        var end=coordinates("areaEnd");
        if (!requiresItem) end.executes(this::machine);
        end.then(text("items").suggests(this::items).executes(this::machine));
        return Commands.literal(id).then(Commands.literal("无").executes(this::machine)).then(Commands.literal("none").executes(this::machine))
                .then(coordinates("areaStart").then(end));
    }

    private CompletableFuture<Suggestions> items(CommandContext<CommandSourceStack> ctx,SuggestionsBuilder builder) {
        String rest=builder.getRemaining();
        int index=Math.max(rest.lastIndexOf(';'),rest.lastIndexOf('；'))+1;
        while (index<rest.length() && Character.isWhitespace(rest.charAt(index))) index++;
        var current=builder.createOffset(builder.getStart()+index);
        String query=current.getRemaining();
        int blank=query.indexOf(' ');
        if (blank>0) {
            int offset=blank+1;
            while (offset<query.length() && Character.isWhitespace(query.charAt(offset))) offset++;
            return SharedSuggestionProvider.suggest(List.of("1","16","64"),current.createOffset(current.getStart()+offset));
        }
        var p=partner.apply(ctx.getSource());
        return p==null ? Suggestions.empty() : SharedSuggestionProvider.suggest(p.itemSuggestions(query),current);
    }

    SuggestionProvider<CommandSourceStack> tasks(boolean queued) {
        return (ctx,builder) -> labelSuggestions(data(ctx,p -> p.taskSuggestions(queued)),builder);
    }

    SuggestionProvider<CommandSourceStack> tools() {
        return (ctx,builder) -> labelSuggestions(data(ctx,Partner::toolSuggestions),builder);
    }

    private RequiredArgumentBuilder<CommandSourceStack,String> machineId() {
        return Commands.argument("machineId",StringArgumentType.string())
                .suggests((ctx,builder) -> labelSuggestions(data(ctx,Partner::machineSuggestions),builder));
    }

    private RequiredArgumentBuilder<CommandSourceStack,String> checkpointId(String name) {
        return word(name).suggests((ctx,builder) -> labelSuggestions(data(ctx,Partner::checkpointSuggestions),builder));
    }

    private static RequiredArgumentBuilder<CommandSourceStack,String> word(String name) {
        return Commands.argument(name,StringArgumentType.word());
    }

    private static RequiredArgumentBuilder<CommandSourceStack,String> text(String name) {
        return Commands.argument(name,StringArgumentType.greedyString());
    }

    private static RequiredArgumentBuilder<CommandSourceStack,Integer> ticks(String name) {
        return Commands.argument(name,IntegerArgumentType.integer(1,72000)).suggests((ctx,builder) -> tickSuggestions(builder));
    }

    private static CompletableFuture<Suggestions> tickSuggestions(SuggestionsBuilder builder) {
        return SharedSuggestionProvider.suggest(List.of("1","20","100","200","400","1000","2000"),builder);
    }

    private static RequiredArgumentBuilder<CommandSourceStack,net.minecraft.commands.arguments.coordinates.Coordinates> coordinates(String name) {
        return Commands.argument(name,BlockPosArgument.blockPos());
    }

    private RequiredArgumentBuilder<CommandSourceStack,BlockPredicateArgument.Result> predicate(String name) {
        return Commands.argument(name,BlockPredicateArgument.blockPredicate(registries));
    }

    private Map<String,String> data(CommandContext<CommandSourceStack> ctx,Function<Partner,Map<String,String>> fetch) {
        var p=partner.apply(ctx.getSource());
        return p==null ? Map.of() : fetch.apply(p);
    }

    private static CompletableFuture<Suggestions> labelSuggestions(Map<String,String> values,SuggestionsBuilder builder) {
        String prefix=builder.getRemainingLowerCase().replaceFirst("^[\"“]","");
        int count=0;
        for (var entry : values.entrySet()) {
            if (!entry.getKey().toLowerCase(Locale.ROOT).startsWith(prefix)
                    && (prefix.isEmpty() || !entry.getValue().toLowerCase(Locale.ROOT).startsWith(prefix))) continue;
            builder.suggest(entry.getKey(),Component.literal(entry.getValue()));
            if (++count==64) break;
        }
        return builder.buildFuture();
    }

    private int machine(CommandContext<CommandSourceStack> ctx) { return dispatch(ctx,"machine"); }
    private int checkpoint(CommandContext<CommandSourceStack> ctx) { return dispatch(ctx,"checkpoint"); }

    private int dispatch(CommandContext<CommandSourceStack> ctx,String group) {
        var nodes=ctx.getNodes();
        var command=new StringBuilder(ctx.getInput());
        int tail=0;
        for (var node : nodes) {
            if (node.getNode().getName().equals(group)) {
                tail=node.getRange().getEnd();
                break;
            }
        }
        for (var node : nodes.reversed()) {
            if (node.getRange().getStart()<tail) continue;
            String replacement=switch (node.getNode().getName()) {
                case "position","areaStart","areaEnd" -> {
                    var pos=BlockPosArgument.getBlockPos(ctx,node.getNode().getName());
                    yield pos.getX()+" "+pos.getY()+" "+pos.getZ();
                }
                case "pattern","previous","next" -> node.getRange().get(ctx.getInput()).replaceAll("\\s+","");
                default -> null;
            };
            if (replacement!=null) command.replace(node.getRange().getStart(),node.getRange().getEnd(),replacement);
        }
        return execute.run(ctx.getSource(),group,command.substring(tail).strip());
    }
}
