package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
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
    private final GoalLedger ledger;
    private String task;
    private String urgent;
    private Call call;
    private Path ledgerBackup;
    private long blockedAt;
    private int excavatedBeforeFault, coveredBeforeFault;
    private String faultedJob;

    PlanningFixture(Partner partner,ServerPlayer owner,GoalLedger ledger) {
        this.partner=partner;
        this.owner=owner;
        this.ledger=ledger;
    }

    @Override public boolean available() { return true; }

    @Override public Model.Request request(List<Map<String,String>> messages,String task,String complexity,boolean shorterRetry) {
        if (task.equals(urgent)) return new Model.Request(CompletableFuture.completedFuture(
                new Model.Reply("{\"done\":\"收到。\",\"dialogue\":true}",Map.of())),Map.of("provider","scripted","model","regression"));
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
        if (op.equals("planBlockSave")) return blockCheckpoint();
        if (op.equals("planUnblockSave")) return restoreCheckpoint();
        if (op.equals("planCheckSave")) return persistedCheckpoint();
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
        if (op.equals("planInterrupt")) {
            var action=ledger.goal.getAsJsonObject("action");
            if (action==null || !action.get("tool").getAsString().equals("mine.prospect")) return null;
            var progress=action.getAsJsonObject("progress");
            if (progress==null || progress.get("scannedChunks").getAsInt()==0) return null;
            partner.enqueue(owner,"请简单回复收到。",true);
            urgent=partner.taskSuggestions(false).keySet().stream().filter(id -> !id.equals(task)).findFirst().orElseThrow();
            return AICraft.JSON.toJsonTree(Map.of("queued",true));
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
        if (step.has("minReusedChunks")) {
            var evidence=call.goal().getAsJsonObject("lastResult").getAsJsonObject("receipt").getAsJsonObject("evidence");
            if (evidence.get("reusedChunks").getAsInt()<step.get("minReusedChunks").getAsInt())
                throw new IllegalStateException("PROSPECT_COVERAGE_WAS_NOT_REUSED");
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

    private JsonElement blockCheckpoint() {
        var prospect=ledger.goal.getAsJsonObject(Prospecting.DEFERRED);
        if (prospect==null) return null;
        int excavated=prospect.getAsJsonObject("checkpoint").get("excavated").getAsInt();
        if (excavated==0 || !hasProspectTarget(ledger.goal)) return null;
        try {
            var backup=ledger.file.resolveSibling("regression-goal-backup.json");
            Files.move(ledger.file,backup);
            ledgerBackup=backup;
            Files.createDirectory(ledger.file);
        } catch (IOException error) { throw new IllegalStateException("CHECKPOINT_FAULT_SETUP_FAILED",error); }
        faultedJob=prospect.get("job").getAsString();
        excavatedBeforeFault=excavated;
        coveredBeforeFault=coveredChunks(ledger.goal);
        blockedAt=owner.level().getGameTime();
        return AICraft.JSON.toJsonTree(Map.of("blocked",true));
    }

    private JsonElement restoreCheckpoint() {
        if (owner.level().getGameTime()-blockedAt<45) return null;
        var prospect=ledger.goal.getAsJsonObject(Prospecting.DEFERRED);
        boolean advanced=prospect!=null && prospect.getAsJsonObject("checkpoint").get("excavated").getAsInt()>excavatedBeforeFault;
        boolean sameJob=prospect!=null && faultedJob.equals(prospect.get("job").getAsString());
        restoreGoalFile();
        return AICraft.JSON.toJsonTree(Map.of("active",ledger.state().equals("active"),"advanced",advanced,
                "sameJob",sameJob,"targetsRetained",hasProspectTarget(ledger.goal),
                "coverageRetained",coveredChunks(ledger.goal)>=coveredBeforeFault));
    }

    private JsonElement persistedCheckpoint() {
        try {
            var saved=JsonParser.parseString(Files.readString(ledger.file)).getAsJsonObject();
            var prospect=saved.getAsJsonObject(Prospecting.DEFERRED);
            if (prospect==null || !faultedJob.equals(prospect.get("job").getAsString())
                    || prospect.getAsJsonObject("checkpoint").get("excavated").getAsInt()<=excavatedBeforeFault) return null;
            return AICraft.JSON.toJsonTree(Map.of("saved",true,"targetsRetained",hasProspectTarget(saved),
                    "coverageRetained",coveredChunks(saved)>=coveredBeforeFault));
        } catch (IOException error) { throw new IllegalStateException("CHECKPOINT_TEST_READ_FAILED",error); }
    }

    private static boolean hasProspectTarget(JsonObject goal) {
        var bands=goal.getAsJsonObject(ProspectSearch.FIELD);
        if (bands==null) return false;
        for (var band : bands.asMap().values())
            for (var chunk : band.getAsJsonObject().asMap().values())
                if (!chunk.getAsJsonObject().getAsJsonArray("targets").isEmpty()) return true;
        return false;
    }

    private static int coveredChunks(JsonObject goal) {
        var bands=goal.getAsJsonObject(ProspectSearch.FIELD);
        if (bands==null) return 0;
        int scanned=0;
        for (var band : bands.asMap().values())
            for (var chunk : band.getAsJsonObject().asMap().values())
                if (chunk.getAsJsonObject().get("hits").getAsInt()>=0) scanned++;
        return scanned;
    }

    private void restoreGoalFile() {
        if (ledgerBackup==null) return;
        try {
            if (Files.isDirectory(ledger.file)) Files.delete(ledger.file);
            Files.move(ledgerBackup,ledger.file);
            ledgerBackup=null;
        } catch (IOException error) { throw new IllegalStateException("CHECKPOINT_FAULT_RESTORE_FAILED",error); }
    }

    private static String repeatedUpdate(JsonObject update) {
        String prefix=update.get("prefix").getAsString();
        int length=Tools.integer(update.get("length"),"length",prefix.length(),4000);
        return prefix+"甲".repeat(length-prefix.length());
    }

    void reset() {
        restoreGoalFile();
        if (task!=null) install(Model.LIVE_PLANNER);
    }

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
