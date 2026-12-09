package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerPlayer;

/** Records changes in the live transfer, without reading or writing files on each tick. */
final class TransferProbe {
    private final JsonArray samples;
    private JsonObject previous;
    private long activeTicks;
    private long activeNanos;
    private long lastTick;
    private long lastNanos;
    private boolean running;
    private boolean waitingForResume;

    TransferProbe(JsonObject saved) {
        samples = saved == null ? new JsonArray() : saved.getAsJsonArray("samples");
        if (saved != null) {
            activeTicks = saved.get("activeTicks").getAsLong();
            activeNanos = saved.get("activeNanos").getAsLong();
            waitingForResume = true;
        }
    }

    void capture(long tick, ServerPlayer actor, JsonObject goal, String marker) {
        if (waitingForResume && !"transferResume".equals(marker) || goal == null) return;
        var progress = goal.getAsJsonObject("transfer");
        var phase = goal.get("state").getAsString();
        boolean terminal = progress == null;
        if (terminal) {
            var last = goal.getAsJsonObject("lastResult");
            if (samples.isEmpty() || last == null || !TransferWork.TOOL.equals(last.get("tool").getAsString())) return;
            progress = last.getAsJsonObject("receipt").getAsJsonObject("evidence");
        }
        var carry = progress.getAsJsonObject("carry");
        var sample = new JsonObject();
        sample.addProperty("state", phase);
        sample.addProperty("dimension", WorldAccess.dimension(actor.level()));
        sample.add("amount", progress.get("amount"));
        sample.add("delivered", progress.get("delivered"));
        sample.add("writes", progress.get("writes"));
        sample.addProperty("inTransit", terminal ? progress.get("inTransit").getAsInt()
                : carry == null ? 0 : carry.get("count").getAsInt());

        long now = System.nanoTime();
        if (running) {
            activeTicks += tick - lastTick;
            activeNanos += now - lastNanos;
        }
        lastTick = tick;
        lastNanos = now;
        waitingForResume = "restart".equals(marker);
        running = !terminal && phase.equals("active") && !waitingForResume;
        if (marker != null || !sample.equals(previous)) {
            previous = sample;
            var row = sample.deepCopy();
            row.addProperty("activeTicks", activeTicks);
            row.addProperty("activeNanos", activeNanos);
            if (marker != null) row.addProperty("marker", marker);
            samples.add(row);
        }
    }

    JsonObject snapshot() {
        var result = new JsonObject();
        result.addProperty("activeTicks", activeTicks);
        result.addProperty("activeNanos", activeNanos);
        result.add("samples", samples);
        return result;
    }
}
