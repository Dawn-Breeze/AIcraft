package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ServerPlayer;

/** Supplies scripted replies through the normal planner and dispatcher, without a provider. */
final class PlanningFixture implements Model.Planner {
    private record Call(JsonObject context,String complexity,boolean shorterRetry,CompletableFuture<Model.Reply> response) {
        JsonObject goal() { return context.getAsJsonObject("goal"); }
    }

    private final Partner partner;
    private final ServerPlayer owner;
    private String task;
    private Call call;

    PlanningFixture(Partner partner,ServerPlayer owner) {
        this.partner=partner;
        this.owner=owner;
    }

    @Override public boolean available() { return true; }

    @Override public Model.Request request(List<Map<String,String>> messages,String task,String complexity,boolean shorterRetry) {
        if (!task.equals(this.task) || call!=null) throw new IllegalStateException("UNEXPECTED_PLANNING_REQUEST");
        var context=JsonParser.parseString(messages.getLast().get("content")).getAsJsonObject();
        var response=new CompletableFuture<Model.Reply>() {
            // Simulate a provider that sends a response even after cancellation.
            @Override public boolean cancel(boolean interrupt) { return false; }
        };
        call=new Call(context,complexity,shorterRetry,response);
        return new Model.Request(response,Map.of("provider","scripted","model","regression"));
    }

    JsonElement step(String op,JsonObject step) {
        if (op.equals("planStart")) {
            if (task!=null || !Model.key().isBlank()) throw new IllegalStateException("PLANNING_FIXTURE_REQUIRES_EMPTY_SESSION");
            install(this);
            partner.enqueue(owner,step.get("instruction").getAsString(),false);
            task=partner.taskSuggestions(false).keySet().iterator().next();
            for (var update:step.getAsJsonArray("updates")) {
                String text=update.isJsonPrimitive() ? update.getAsString() : repeatedUpdate(update.getAsJsonObject());
                partner.replyTask(owner,task,text);
            }
            return AICraft.JSON.toJsonTree(Map.of("started",true));
        }
        if (op.equals("planUpdate")) {
            partner.replyTask(owner,task,step.get("update").getAsString());
            return AICraft.JSON.toJsonTree(Map.of("updated",true));
        }
        if (call==null) return null;
        if (step.has("expectComplexity") && !step.get("expectComplexity").getAsString().equals(call.complexity()))
            throw new IllegalStateException("PLANNING_COMPLEXITY_MISMATCH " + call.complexity());
        if (step.has("expectShorterRetry") && step.get("expectShorterRetry").getAsBoolean()!=call.shorterRetry())
            throw new IllegalStateException("PLANNING_SHORTER_RETRY_MISMATCH");
        if (step.has("expectCompletionTool")) {
            var candidates=call.context().getAsJsonArray("completionEvidence");
            if (candidates == null || candidates.isEmpty()
                    || !step.get("expectCompletionTool").equals(candidates.get(0).getAsJsonObject().get("tool")))
                throw new IllegalStateException("PLANNING_COMPLETION_EVIDENCE_MISSING");
        }
        if (step.has("pageContains")) {
            var evidence=call.goal().getAsJsonObject("lastResult").getAsJsonObject("receipt").getAsJsonObject("evidence");
            if (!evidence.get("text").getAsString().contains(step.get("pageContains").getAsString()))
                throw new IllegalStateException("TASK_UPDATE_PAGE_TEXT_MISSING");
        }
        if (step.has("expectHiddenTools")) {
            var catalog=call.context().getAsJsonObject("tools");
            for (var id : step.getAsJsonArray("expectHiddenTools"))
                if (catalog.has(id.getAsString())) throw new IllegalStateException("UNEXPECTED_DEFAULT_TOOL " + id.getAsString());
        }
        if (op.equals("planContext")) return call.context();
        if (!op.equals("planPending")) {
            var current=call;
            call=null;
            if (op.equals("planRevise")) partner.replyTask(owner,task,step.get("update").getAsString());
            boolean sent = step.has("providerError")
                    ? current.response().completeExceptionally(new IllegalStateException(step.get("providerError").getAsString()))
                    : current.response().complete(new Model.Reply(step.getAsJsonObject("reply").toString(),Map.of()));
            if (!sent)
                throw new IllegalStateException("FAILED_TO_DELIVER_SCRIPTED_RESPONSE");
            return current.goal();
        }
        return call.goal();
    }

    private static String repeatedUpdate(JsonObject update) {
        String prefix=update.get("prefix").getAsString();
        int length=Tools.integer(update.get("length"),"length",prefix.length(),4000);
        return prefix+"甲".repeat(length-prefix.length());
    }

    void reset() { if (task!=null) install(Model.LIVE_PLANNER); }

    private void install(Model.Planner planner) {
        try {
            var field=Partner.class.getDeclaredField("planner");
            field.setAccessible(true);
            field.set(partner,planner);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("PLANNING_FIXTURE_UNAVAILABLE",error);
        }
    }

    static JsonElement archiveReceipt(Path directory) {
        var journal=new Journal(directory);
        String olderJob="first-observation";
        var original=Map.of("message","旧回执里的中文与 🧭");
        journal.append("tool/result",null,Map.of("job",olderJob,"tool","body.status","receipt",Work.Receipt.verified(original)));
        for (int index=0;index<512;index++) {
            journal.append("tool/result",null,Map.of("job","recent-"+index,"tool","body.status","receipt",Work.Receipt.verified(Map.of())));
        }
        var expected=AICraft.JSON.toJsonTree(original);
        return AICraft.JSON.toJsonTree(Map.of("live",expected.equals(evidence(journal,olderJob)),
                "reopened",expected.equals(evidence(new Journal(directory),olderJob))));
    }

    private static JsonElement evidence(Journal journal,String job) {
        return journal.receipt(job).getAsJsonObject("data").getAsJsonObject("receipt").get("evidence");
    }
}
