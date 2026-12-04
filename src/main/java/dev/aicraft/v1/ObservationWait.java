package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;

/** One bounded observation, with the server tick as its clock. */
final class ObservationWait implements Work {
    record Settings(int timeoutTicks,int stableTicks,boolean requireChange) {
        static Settings from(JsonObject args) {
            int timeout=Tools.integer(args.get("timeoutTicks"),"timeoutTicks",1,12000);
            int stable=args.has("stableTicks") ? Tools.integer(args.get("stableTicks"),"stableTicks",1,timeout) : 1;
            return new Settings(timeout,stable,args.has("requireChange") && Tools.bool(args,"requireChange"));
        }
    }

    record Sample(boolean match,Object value,Map<String,Object> evidence,Map<String,Object> binding,
                  List<Object> identity,String error) {
        static Sample read(boolean match,Object value,Map<String,Object> evidence) {
            return new Sample(match,value,evidence,Map.of(),List.of(),"");
        }
        static Sample blocked(String code,Map<String,Object> evidence) {
            return new Sample(false,null,evidence,Map.of(),List.of(),code);
        }
    }

    private final RobotBody body;
    private final ServerLevel world;
    private final Settings settings;
    private final Supplier<Sample> probe;
    private long until;
    private long sampledAt=Long.MIN_VALUE;
    private int samples, consecutive;
    private JsonElement baseline, binding;
    private List<Object> identity=List.of();
    private boolean sawChange, cancelled, restored;
    private Map<String,Object> recent=Map.of();
    private Receipt terminal;

    ObservationWait(RobotBody body,Settings settings,Supplier<Sample> probe) {
        this.body=body;
        this.world=body.player().level();
        this.settings=settings;
        this.probe=probe;
        until=world.getGameTime()+settings.timeoutTicks();
    }

    long deadline() { return until; }

    JsonObject checkpoint() {
        var state=new JsonObject();
        if (baseline!=null) state.add("baseline",baseline.deepCopy());
        if (binding!=null) state.add("binding",binding.deepCopy());
        state.addProperty("sawChange",sawChange);
        state.addProperty("samples",samples);
        return state;
    }

    void restore(long deadline,JsonObject state,ObservationWait previous) {
        until=deadline;
        if (state==null) return;
        baseline=state.get("baseline");
        binding=state.get("binding");
        sawChange=state.has("sawChange") && state.get("sawChange").getAsBoolean();
        samples=state.has("samples") ? state.get("samples").getAsInt() : 0;
        if (previous!=null && previous.world==world) {
            identity=previous.identity;
            recent=previous.recent;
        } else restored=binding!=null;
    }

    @Override public Receipt tick() {
        if (terminal!=null) return terminal;
        if (cancelled) return finish(Receipt.partial("WAIT_CANCELLED",evidence()));
        if (!body.online() || !body.player().isAlive()) return finish(Receipt.blocked("BODY_UNAVAILABLE",evidence()));
        if (body.player().level()!=world) return finish(Receipt.blocked("DIMENSION_CHANGED",evidence()));
        long now=world.getGameTime();
        if (now>until) return finish(Receipt.blocked("WAIT_TIMEOUT",evidence()));
        if (sampledAt==now) return null;
        var sample=probe.get();
        recent=sample.evidence();
        if (!sample.error().isEmpty()) return finish(Receipt.blocked(sample.error(),evidence()));
        var observedBinding=AICraft.JSON.toJsonTree(sample.binding());
        if (binding!=null && !binding.equals(observedBinding)) {
            return finish(Receipt.blocked("WAIT_TARGET_CHANGED",evidence()));
        }
        if (!identity.isEmpty() && !identity.equals(sample.identity())) {
            return finish(Receipt.blocked("WAIT_TARGET_REPLACED_OR_RELOADED",evidence()));
        }
        binding=observedBinding;
        identity=sample.identity();
        var value=AICraft.JSON.toJsonTree(sample.value());
        if (baseline==null) baseline=value;
        else if (!baseline.equals(value)) sawChange=true;
        samples++;
        if (sample.match() && (!settings.requireChange() || sawChange)) {
            consecutive=sampledAt==now-1 ? consecutive+1 : 1;
        } else consecutive=0;
        sampledAt=now;
        if (consecutive>=settings.stableTicks()) return finish(Receipt.verified(evidence()));
        return now>=until ? finish(Receipt.blocked("WAIT_TIMEOUT",evidence())) : null;
    }

    private Receipt finish(Receipt receipt) {
        terminal=receipt;
        return receipt;
    }

    private Map<String,Object> evidence() {
        var result=new LinkedHashMap<>(recent);
        result.put("dimension",WorldAccess.dimension(world));
        result.put("ticks",samples);
        result.put("consecutiveTicks",consecutive);
        result.put("deadlineGameTime",until);
        if (sampledAt!=Long.MIN_VALUE) result.put("gameTime",sampledAt);
        if (baseline!=null) result.put("baseline",baseline);
        result.put("observedChange",sawChange);
        if (restored) result.put("restoredBinding",true);
        return result;
    }

    @Override public Object progress() { return evidence(); }
    @Override public void cancel() { cancelled=true; }
    @Override public boolean yieldForDefense() { return true; }
}
