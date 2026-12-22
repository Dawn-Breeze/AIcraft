package dev.aicraft.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class PlanningBudget {
    static final String FIELD = "planningBudget";
    private static final int MAX_ESCALATIONS = 2;
    private static final Pattern MULTI_STAGE = Pattern.compile(
            "多阶段|多步骤|分阶段|第[一二三四五六七八九十1-9]+阶段.+第[一二三四五六七八九十1-9]+阶段|然后|之后再|之后把|接着|先.+再|依次|分批|间隔|跨维度|跨平台|下界.+(?:门|高速|到)|穿过.+传送门|总结.+技能|写入.+skill|\\bthen\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Set<String> BLOCKERS = Set.of("NO_ROUTE", "NO_KNOWN_CONNECTION", "NO_REACHABLE_ROUTE",
            "NO_NEW_PREFIX", "NAVIGATION_STALLED", "EFFECT_UNCONFIRMED", "SKILL_STEP_INCOMPLETE", "TRANSFER_NO_ROUTE",
            "TARGET_HAS_NO_SUPPORT", "NO_INTERACTION_STANCE", "PROGRESS_STALLED", "WATER_ESCAPE_STALLED", "FOOD_RESERVE_EMPTY");

    private PlanningBudget() {}

    /** An update is persisted once the corresponding planner request has been dispatched. */
    record Turn(String reason, JsonObject update) {}
    private static final Turn ROUTINE = new Turn("", null);

    static Turn next(JsonObject goal, int revision) {
        var previous = goal.getAsJsonObject(FIELD);
        boolean first = previous == null || previous.get("revision").getAsInt() != revision;
        var state = first ? new JsonObject() : previous.deepCopy();
        if (first) {
            state.addProperty("revision", revision);
            state.add("escalations", new JsonArray());
        }

        var used = state.getAsJsonArray("escalations");
        int idle=TaskActivity.idle(goal);
        var metrics=goal.getAsJsonObject("metrics");
        long turns=metrics!=null&&metrics.has("requests")?metrics.get("requests").getAsLong():0;
        long progress=0;
        if(metrics!=null)for(String k:List.of("objectiveAdvances","goalsMet","milestones"))
            if(metrics.has(k))progress+=metrics.get(k).getAsLong();
        long prior=state.has("lastAdvance")?state.get("lastAdvance").getAsLong():0;
        long previousReview=state.has("strategyReview")?state.get("strategyReview").getAsLong():-20;
        if(progress<prior||progress>=prior+4){
            used=new JsonArray();state.add("escalations",used);state.addProperty("lastAdvance",progress);
        }
        // A long job by itself is not a reason to switch inference profiles.
        // Review once per distinct stall. Movement and inventory churn do not renew this credit.
        String stall=revision+"/"+progress+"/"+Warehouse.get(goal,"replan","");
        if(!first && !goal.has("lastError")&&!goal.has("planningWarning")
                && (idle>=6||goal.has("replan")) && !stall.equals(Warehouse.get(state,"reviewedStall",""))
                && turns-previousReview>=20){
            state.addProperty("reviewedStall",stall);
            state.addProperty("strategyReview",turns);
            return new Turn("reassess_goals",state);
        }
        var interrupted = goal.getAsJsonObject("action");
        String reason = "world_action_recovery";
        String key = interrupted != null && goal.has("recoveryScene") ? interrupted.get("job").getAsString() : null;
        if (key != null) {
            key = "recovery:" + key;
        } else if (!first) {
            reason = "blocked_world_operation";
            key = blocker(goal.getAsJsonObject("lastResult"), revision);
        }
        if (key != null && used.size() < MAX_ESCALATIONS && !used.contains(new JsonPrimitive(key))) {
            used.add(key);
            return new Turn(reason,state);
        }
        if (!first) return state.equals(previous)?ROUTINE:new Turn("",state);
        if (revision > 0) return new Turn("intent_revised",state);
        if (goal.get("learning").getAsBoolean()) return new Turn("skill_learning",state);
        return new Turn(MULTI_STAGE.matcher(goal.get("instruction").getAsString()).find() ? "multi_stage_or_cross_dimension" : "",state);
    }

    private static String blocker(JsonObject last, int revision) {
        if (last == null || (last.has("intentRevision") ? last.get("intentRevision").getAsInt() : 0) != revision) return null;
        var receipt = last.getAsJsonObject("receipt");
        var code = receipt == null ? last.get("code") : receipt.get("code");
        if (code == null || !BLOCKERS.contains(code.getAsString())) return null;
        var identity = new JsonObject();
        for (String field : List.of("tool", "dimension")) identity.add(field,last.get(field));
        identity.add("code",code);
        var args = last.getAsJsonObject("args");
        if (args != null) {
            for (String field : List.of("fromDimension","toDimension","item","op","mode"))
                if (args.has(field)) identity.add(field,args.get(field));
        }
        return identity.toString();
    }
}
