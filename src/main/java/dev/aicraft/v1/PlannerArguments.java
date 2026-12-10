package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class PlannerArguments {
    private static final Set<String> LOCAL_TARGETS = Set.of("world.block", "world.goto", "world.wait_block",
            "world.find", "world.tally", "world.collect", "inventory.inspect", "inventory.take", "inventory.put", "inventory.move", "inventory.wait_item", "inventory.wait_processing");
    private static final Pattern POSITION = Pattern.compile("\\[\\s*(-?\\d{1,8})\\s*[,，]\\s*(-?\\d{1,4})\\s*[,，]\\s*(-?\\d{1,8})\\s*\\]");
    private static final Pattern ORDINAL = Pattern.compile("第\\s*([0-9]{1,2}|[一二两三四五六七八九十]{1,3})\\s*个?\\s*(?:槽(?:位)?|格子?)");
    private static final Pattern STORAGE = Pattern.compile("木桶|箱子|箱|容器|潜影盒");
    private static final Pattern STORE = Pattern.compile("放|存入|存到|装入|装进");
    private static final Pattern AMBIGUOUS = Pattern.compile("不要|禁止|不许|别放|勿|不放|或者|任意|[0-9一二三四五六七八九十]\\s*[到至]\\s*第");
    private static final String ROCKET = "(?:烟花|火箭|fireworks?|rockets?)";
    private static final Pattern FLIGHT_DENIED = Pattern.compile("(?iu)(?:只(?:能|准|允许)?步行|仅步行|walk only|"
            +"(?:不要|禁止|不许|不准|不得|不能|勿|别)(?:再|随意)?(?:使用|消耗|拿出|取出|动用|用|飞)"
            +"[^。！？；;\\n]{0,20}(?:"+ROCKET+"|鞘翅|elytra)|不用\\s*(?:"+ROCKET+"|鞘翅)|no (?:fireworks?|rockets?|elytra))");
    private static final Pattern ROCKET_LIMIT = Pattern.compile("(?iu)(?:(?:最多|上限|至多|只用|只准用|up to|at most)"
            +"[^。！？；;\\n]{0,24}"+ROCKET+"|"+ROCKET+"[^。！？；;\\n]{0,12}(?:上限|最多|预算)[^。！？；;\\n]{0,6}[0-9一二三四五六七八九十])");
    private static final Pattern FLIGHT_GRANTED = Pattern.compile("(?iu)(?:(?:(?:允许|可以|准许|授权|同意)(?:你|机器人)?\\s*(?:自行|按需|自由)?"
            +"(?:使用|消耗|用|取用|补充|分配)|(?:按需|随意|自行)(?:使用|用|取用|补充)|may use|feel free to use|allowed to use)"
            +"[^。！？；;\\n]{0,48}"+ROCKET+"|"+ROCKET+"\\s*(?:随便用|按需用|可以用|准许使用|are allowed))");
    private static final Pattern ROCKET_QUESTION = Pattern.compile("(?iu)"+ROCKET);
    private static final Pattern APPROVAL_QUESTION = Pattern.compile("(?iu)是否|能否|可否|可以|允许|授权|许可|要不要|同意|may i|permission|allowed");

    private PlannerArguments() {}

    record DestinationSlot(List<Integer> pos, int ordinal) {}

    static DestinationSlot destinationSlot(JsonObject goal) {
        var updates = goal.getAsJsonArray("updates");
        String text = updates.isEmpty() ? goal.get("instruction").getAsString()
                : updates.get(updates.size() - 1).getAsJsonObject().get("text").getAsString();
        if (!STORAGE.matcher(text).find() || !STORE.matcher(text).find() || AMBIGUOUS.matcher(text).find()) return null;
        var pos = POSITION.matcher(text);
        var slot = ORDINAL.matcher(text);
        if (!pos.find() || !slot.find()) return null;
        var coordinates = List.of(Integer.parseInt(pos.group(1)), Integer.parseInt(pos.group(2)), Integer.parseInt(pos.group(3)));
        int ordinal = ordinal(slot.group(1));
        if (ordinal < 1 || ordinal > 54 || pos.find() || slot.find()) return null;
        return new DestinationSlot(coordinates,ordinal);
    }

    private static int ordinal(String value) {
        if (Character.isDigit(value.charAt(0))) return Integer.parseInt(value);
        int tens = value.indexOf('十');
        if (tens == 0 && value.length() <= 2) return 10 + (value.length() == 1 ? 0 : digit(value.charAt(1)));
        if (tens == 1 && value.length() <= 3) return digit(value.charAt(0)) * 10 + (value.length() == 2 ? 0 : digit(value.charAt(2)));
        return value.length() == 1 ? digit(value.charAt(0)) : 0;
    }

    private static int digit(char value) { return value == '两' ? 2 : "〇一二三四五六七八九".indexOf(value); }

    static JsonObject resolve(String tool, JsonObject supplied, JsonObject goal, String dimension) {
        var args = supplied.deepCopy();
        if (LOCAL_TARGETS.contains(tool) && args.has("dimension")) {
            String specified = Tools.optionalId(args,"dimension");
            if (!dimension.equals(specified)) throw new IllegalArgumentException("LOCAL_TOOL_DIMENSION_MISMATCH " + dimension);
            args.remove("dimension");
        }
        if (tool.equals("world.find") || tool.equals("world.tally")) ScanBounds.normalizePlanner(args);
        String slotField = tool.equals("inventory.put") ? "slot" : tool.equals("inventory.move")
                && isFlag(args,"fromPack",true) && isFlag(args,"toPack",false) ? "to" : null;
        if (slotField == null || args.has("entity") || !args.has("pos")) return args;
        var expected = destinationSlot(goal);
        if (expected == null || !AICraft.JSON.toJsonTree(expected.pos()).equals(args.get("pos"))) return args;
        var provided = args.get(slotField);
        if (provided == null || provided.isJsonPrimitive() && provided.getAsJsonPrimitive().isNumber()
                && provided.getAsBigDecimal().compareTo(java.math.BigDecimal.valueOf(expected.ordinal())) == 0) {
            var address = new JsonObject();
            address.addProperty("ordinal",expected.ordinal());
            args.add(slotField,address);
        }
        return args;
    }

    static boolean automaticRocketsAllowed(JsonObject goal) {
        boolean allowed=applyRocketPermission(false,goal.get("instruction").getAsString());
        for (var update : goal.getAsJsonArray("updates"))
            allowed=applyRocketPermission(allowed,update.getAsJsonObject().get("text").getAsString());
        return allowed;
    }

    private static boolean applyRocketPermission(boolean previous,String text) {
        if (FLIGHT_DENIED.matcher(text).find() || ROCKET_LIMIT.matcher(text).find()) return false;
        return previous || FLIGHT_GRANTED.matcher(text).find();
    }

    static boolean redundantRocketQuestion(JsonObject goal,String question) {
        return automaticRocketsAllowed(goal) && ROCKET_QUESTION.matcher(question).find()
                && APPROVAL_QUESTION.matcher(question).find();
    }

    static void applyFlightBudget(String tool,JsonObject args,JsonObject goal,RobotBody body,RouteBook routes) {
        if (args.has("maxRockets") || args.has("allowElytra") && !Tools.bool(args,"allowElytra")
                || !automaticRocketsAllowed(goal)) return;
        var actor=body.player();
        int cap=16;
        net.minecraft.core.BlockPos target;
        switch (tool) {
            case "route.go" -> {
                cap=64;
                target=routes.destination(body,args).pos();
            }
            case "travel.go" -> {
                String method=Tools.string(args,"method",12);
                if (!Set.of("auto","elytra").contains(method)) return;
                if (method.equals("elytra")) cap=64;
                target=Tools.position(args,"pos");
            }
            case "world.goto" -> {
                if (!"feet".equals(Tools.string(args,"mode",12))) return;
                target=Tools.position(args,"pos");
            }
            case "travel.assess" -> target=Tools.position(args,"pos");
            default -> { return; }
        }
        args.addProperty("maxRockets",FlightRockets.automaticBudget(actor,target,cap));
    }

    private static boolean isFlag(JsonObject args, String field, boolean expected) {
        var value = args.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && value.getAsBoolean() == expected;
    }
}
