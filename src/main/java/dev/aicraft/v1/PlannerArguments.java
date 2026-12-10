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

    private static boolean isFlag(JsonObject args, String field, boolean expected) {
        var value = args.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && value.getAsBoolean() == expected;
    }
}
