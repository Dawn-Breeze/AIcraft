package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;

/** Only complete, affirmative destination commands. Leave qualifiers, references and edits to the planner. */
final class LocalRoute {
    private static final Pattern GO=Pattern.compile("^(?:请)?(?:前往|去|到达|去往|移动到|导航到)\\s*"
            +"(?:(主世界|下界|下届|地狱|末地)\\s*)?(?:坐标\\s*[：:]?\\s*)?"
            +"([+-]?\\d{1,8})[ ，,]+([+-]?\\d{1,4})[ ，,]+([+-]?\\d{1,8})[。！!]?$");
    private static final Pattern MARK=Pattern.compile("^(?:请)?(?:前往|去|返回|回到|回)\\s*(?:地标\\s*)?([\\p{L}0-9_\\-]{1,32})[。！!]?$");

    static JsonObject parse(String instruction,RouteBook routes) {
        var text=instruction.strip();
        var match=GO.matcher(text);
        var args=new JsonObject();
        if (match.matches()) {
            int x=Integer.parseInt(match.group(2)),y=Integer.parseInt(match.group(3)),z=Integer.parseInt(match.group(4));
            if (Math.abs(x)>29999900 || Math.abs(z)>29999900 || y< -2048 || y>2047) return null;
            args.add("pos",AICraft.JSON.toJsonTree(List.of(x,y,z)));
            if (match.group(1)!=null) args.addProperty("dimension",switch (match.group(1)) {
                case "末地" -> "minecraft:the_end";
                case "主世界" -> "minecraft:overworld";
                default -> "minecraft:the_nether";
            });
        } else {
            match=MARK.matcher(text);
            if (!match.matches()) return null;
            var point=routes.uniqueLandmark(match.group(1));
            if (point==null) return null;
            args.addProperty("to",point.id());
        }
        return args;
    }

    static JsonObject decision(JsonObject args,RouteBook.Point destination,RobotBody body,JsonObject last) {
        var reply=new JsonObject();
        if (last==null) {
            reply.addProperty("tool","route.go");
            reply.add("args",args);
        } else {
            if (!last.has("job") || !"route.go".equals(last.has("tool")?last.get("tool").getAsString():"")) return null;
            var actor=body.player();
            BlockPos actual=actor.blockPosition();
            if (!actual.equals(destination.pos()) || !actor.onGround()
                    || !destination.dimension().equals(WorldAccess.dimension(actor.level()))) return null;
            reply.addProperty("done","已到达 "+destination.dimension()+" "+WorldAccess.coords(actual));
            reply.add("evidence",last.get("job"));
        }
        return reply;
    }
}
