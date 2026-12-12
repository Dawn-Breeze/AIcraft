package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/** Bounded offsets relative to the actual scan center. */
record ScanBounds(BlockPos center, BlockPos min, BlockPos max) {
    private static final int MAX_RADIUS = 40;
    private static final int MAX_VERTICAL = 32;

    static ScanBounds read(ServerPlayer actor, JsonObject args) {
        var world = actor.level();
        var center = args.has("center") ? Tools.position(args, "center") : actor.blockPosition();
        int radius = args.has("radius") ? Tools.integer(args.get("radius"), "radius", 1, MAX_RADIUS) : 24;
        JsonElement vertical = args.get("vertical");
        int low, high;
        if (vertical instanceof JsonObject offsets) {
            if (!offsets.keySet().equals(java.util.Set.of("min", "max"))) throw new IllegalArgumentException("EXPECTED_VERTICAL_OFFSETS_MIN_MAX");
            low = Tools.integer(offsets.get("min"), "vertical.min", -MAX_VERTICAL, MAX_VERTICAL);
            high = Tools.integer(offsets.get("max"), "vertical.max", -MAX_VERTICAL, MAX_VERTICAL);
            if (low > high) throw new IllegalArgumentException("VERTICAL_MIN_EXCEEDS_MAX");
        } else {
            high = vertical == null ? 16 : Tools.integer(vertical, "vertical", 1, MAX_VERTICAL);
            low = -high;
        }
        low = Math.max(center.getY() + low, world.getMinY());
        high = Math.min(center.getY() + high, world.getMaxY());
        if (low > high) throw new IllegalArgumentException("HEIGHT_OUTSIDE_DIMENSION");
        return new ScanBounds(center, new BlockPos(center.getX() - radius, low, center.getZ() - radius),
                new BlockPos(center.getX() + radius, high, center.getZ() + radius));
    }

    // Only widen an immediately repeated implicit empty scan. Explicit limits and
    // inventory observations remain exact, and changed feet always get a fresh scan.
    static void expandRepeat(ServerPlayer actor,JsonObject goal,JsonObject args) {
        if (!args.keySet().equals(java.util.Set.of("block"))) return;
        var last=goal.getAsJsonObject("lastResult");
        if (last==null || !last.get("tool").getAsString().equals("world.find")
                || !args.equals(last.get("args")) || !last.get("dimension").getAsString().equals(WorldAccess.dimension(actor.level()))
                || !last.has("intentRevision") || last.get("intentRevision").getAsInt()!=goal.getAsJsonArray("updates").size()) return;
        var receipt=last.has("receipt")?last.getAsJsonObject("receipt"):last;
        if (!receipt.get("state").getAsString().equals("verified")) return;
        var ev=receipt.getAsJsonObject("evidence");
        if (!ev.has("scanComplete") || !ev.get("scanComplete").getAsBoolean() || ev.get("matched").getAsInt()!=0
                || !ev.has("throughGameTime") || actor.level().getGameTime()-ev.get("throughGameTime").getAsLong()>240) return;
        var bounds=read(actor,args);
        if (bounds.min().equals(Tools.position(ev,"min")) && bounds.max().equals(Tools.position(ev,"max"))) {
            args.addProperty("radius",MAX_RADIUS);
            args.addProperty("vertical",MAX_VERTICAL);
        }
    }

    static void normalizePlanner(JsonObject args) {
        if (!args.has("block") && !args.has("group") && args.has("filter")) {
            var filter = args.get("filter");
            if (filter.isJsonPrimitive() && filter.getAsJsonPrimitive().isString()) args.add("block", args.remove("filter"));
            if (filter instanceof JsonObject object && object.size() == 1 && object.has("blocks") && object.get("blocks").isJsonArray()) {
                args.add("block", object.get("blocks"));
                args.remove("filter");
            }
        }
        cap(args, "radius", MAX_RADIUS);
        if (args.get("vertical") instanceof JsonObject offsets) {
            // Clip only a band intersecting our coverage. A wholly out-of-range band needs a new center.
            var lower = number(offsets.get("min"));
            var upper = number(offsets.get("max"));
            if (integer(lower) && integer(upper) && lower.compareTo(BigDecimal.valueOf(MAX_VERTICAL)) <= 0
                    && upper.compareTo(BigDecimal.valueOf(-MAX_VERTICAL)) >= 0) {
                cap(offsets, "max", MAX_VERTICAL);
                if (lower.compareTo(BigDecimal.valueOf(-MAX_VERTICAL)) < 0) offsets.addProperty("min", -MAX_VERTICAL);
            }
        } else cap(args, "vertical", MAX_VERTICAL);
    }

    private static void cap(JsonObject args, String key, int max) {
        var value = number(args.get(key));
        if (integer(value) && value.compareTo(BigDecimal.valueOf(max)) > 0) args.addProperty(key, max);
    }

    private static boolean integer(BigDecimal value) { return value != null && value.stripTrailingZeros().scale() <= 0; }

    private static BigDecimal number(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        try { return value.getAsBigDecimal(); }
        catch (NumberFormatException ignored) { return null; }
    }
}
