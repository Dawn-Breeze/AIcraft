package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** One committed conversation. Never mutate a prefix already routed to the provider.
 * The ledger, not the transcript, remains authoritative on reload or after compaction. */
final class SessionContext {
    record Frame(String scope,List<Map<String,String>> messages,JsonObject snapshot,int added,
                 boolean reset,int estimated) {}
    private String scope="";
    private JsonObject previous;
    private List<Map<String,String>> prefix=List.of();
    private int measured, turns;
    private final Map<String,Set<JsonElement>> published=new HashMap<>();
    private static final List<String> HISTORY=List.of("recentEvidence","completionEvidence");
    private String resetReason="initial";
    String resetReason(){return resetReason;}
    private static Map<String,String> message(String role,String body){
        return Map.of("role",role,"content",body);
    }
    private static int estimate(String text){
        // Conservative heuristic between provider measurements.
        int ascii=0;
        for(int i=0;i<text.length();i++)if(text.charAt(i)<128)ascii++;
        return 12+ascii/2+2*(text.length()-ascii);
    }
    private static JsonObject diff(JsonObject old,JsonObject now){
        var patch=new JsonObject();
        for(var e:now.entrySet()){
            var before=old.get(e.getKey());var value=e.getValue();
            if(value.equals(before))continue;
            if(before instanceof JsonObject a && value instanceof JsonObject b)
                patch.add(e.getKey(),diff(a,b));
            else patch.add(e.getKey(),value);
        }
        for(var key:old.keySet())if(!now.has(key))patch.add(key,JsonNull.INSTANCE);
        return patch;
    }
    Frame prepare(String task,int revision,List<Map<String,String>> full){
        return prepare(task,revision,full,Model.currentConfig());
    }
    Frame prepare(String task,int revision,List<Map<String,String>> full,Model.Config cfg){
        String key=task+"|"+revision+"|"+cfg;
        var state=JsonParser.parseString(full.getLast().get("content")).getAsJsonObject();
        int budget=cfg.contextTokens()-Math.max(Math.min(12288,cfg.contextTokens()/3),cfg.contextTokens()/8);
        // Select a stable directory view BEFORE computing the patch, so a compacted
        // snapshot won't re-send the full catalog on the very next turn.
        if(cfg.contextTokens()<65536){
            state.remove("toolIndex");
            if(state.get("tools") instanceof JsonObject directory){
                for(String name:List.copyOf(directory.keySet())){
                    var tool=directory.getAsJsonObject(name);
                    if(cfg.contextTokens()<24576&&!tool.has("optional")){directory.remove(name);continue;}
                    if(tool.has("description")){
                        tool.addProperty("summary",Tools.brief(tool.remove("description").getAsString()));
                        tool.remove("slotAddressing");tool.remove("targetRule");
                    }
                }
            }
        }
        // Compact on measured context pressure. Long, low-churn sessions can retain the prefix.
        int limit=Math.clamp(cfg.contextTokens()/200,160,900);
        resetReason=previous==null?"initial":!scope.equals(key)?"task_or_config":
                !prefix.getFirst().equals(full.getFirst())?"instructions":turns>=limit?"turn_limit":"";
        if(resetReason.isEmpty()){
            // History already sent to the model is still in this prefix. Do not replay
            // entire sliding windows when only their last row has changed.
            var patch=diff(previous,state);
            for(String k:HISTORY){
                if(!(patch.get(k) instanceof JsonArray entries))continue;
                var old=published.getOrDefault(k,Set.of());
                var additions=new JsonArray();
                for(var row:entries)if(!old.contains(row))additions.add(row);
                patch.remove(k);
                if(!additions.isEmpty())patch.add("new_"+k,additions);
            }
            // Recall and stage logs are historical, never state or authorization.
            // Compare with the previous committed frame, not a rejected/aborted request.
            if(patch.get("goal") instanceof JsonObject changed&&previous.get("goal") instanceof JsonObject old){
                for(String name:List.of("historicalRecall","stageHistory","stageResults")){
                    if(!(changed.get(name) instanceof JsonArray rows)||!(old.get(name) instanceof JsonArray prior))continue;
                    var additions=new JsonArray();
                    var sent=published.getOrDefault("goal."+name,Set.of());
                    for(var row:rows)if(!sent.contains(row)&&!prior.contains(row))additions.add(row);
                    changed.remove(name);
                    if(!additions.isEmpty())patch.add("new_"+name,additions);
                }
            }
            // Restate the live objective at the tail of long transcripts. Never copy the old
            // scene or the catalog back into a delta, even when the planner changes strategy.
            var goal=state.getAsJsonObject("goal");
            if(goal!=null){
                var focus=new JsonObject();
                for(String name:List.of("instruction","stage","replan")){
                    if("instruction".equals(name)&&turns%6!=0&&!goal.has("planningWarning"))continue;
                    if(goal.has(name)&&goal.get(name).isJsonPrimitive()&&goal.get(name).getAsString().length()<=240)
                        focus.add(name,goal.get(name));
                }
                if(goal.get(ProjectPlan.FIELD) instanceof JsonObject plan)ProjectPlan.focus(focus,plan);
                if(goal.get("resumeHint") instanceof JsonObject resume){
                    focus.add("resumeAfterDetour",resume.get("next"));
                    focus.add("priorRevision",new JsonPrimitive(resume.has("priorRevision")));
                }
                if(!focus.isEmpty())patch.add("currentFocus",focus);
            }
            // The scene diff already sends exact inventory changes. Refresh periodically
            // and on recovery, not on every repeated scan of an unchanged inventory.
            if(state.get("scene") instanceof JsonObject scene&&scene.has("inventoryCounts")
                    &&goal!=null&&(turns%6==0||goal.has("uncertainWrite")||goal.has("recoveryScene")
                    ||goal.has("planningWarning")||goal.has("transfer")||goal.has("action"))
                    &&goal.get("lastResult") instanceof JsonObject last
                    &&Set.of("world.find","world.tally","inventory.inspect","world.collect","mine.prospect",
                    "resource.gather","items.obtain").contains(Warehouse.get(last,"tool","")))
                patch.add("liveInventoryIncludingEquipment",scene.get("inventoryCounts"));
            String delta=patch.toString();
            int total=measured+estimate(delta);
            if(total<=budget){
                var messages=new ArrayList<>(prefix);
                messages.add(message("user",delta));
                return new Frame(key,List.copyOf(messages),state,delta.length(),false,total);
            }
            resetReason="context_budget";
        }
        // Preserve current instructions, evidence and recovery constraints before optional history.
        String system=full.getFirst().get("content");
        var goal=state.getAsJsonObject("goal");
        for(String k:List.of("recentEvidence","completedHistory","exploration","wikiTopics","termHints","machines","stageHistory")){
            if(estimate(system)+estimate(state.toString())<=budget)break;
            if(state.has(k))state.remove(k);else goal.remove(k);
        }
        // Trim only recall results, never drop the active project, return pointer or pending work.
        if(goal.get("historicalRecall") instanceof JsonArray recalled){
            int excess=estimate(system)+estimate(state.toString())-budget;
            while(excess>0&&recalled.size()>2){
                String removed=recalled.remove(recalled.size()-1).toString();
                excess-=Math.max(1,estimate(removed)-12);
            }
        }
        String text=state.toString();
        return new Frame(key,List.of(full.getFirst(),message("user",text)),state,text.length(),true,estimate(system)+estimate(text));
    }
    void commit(Frame frame,Model.Reply reply){
        if(reply.content()==null||reply.content().isBlank()){clear();return;}
        var history=new ArrayList<>(frame.messages());
        history.add(message("assistant",reply.content()));
        prefix=List.copyOf(history);
        scope=frame.scope();previous=frame.snapshot();
        // Only commit history after receiving a valid model turn. Retries must not lose evidence.
        if(frame.reset())published.clear();
        for(String k:HISTORY){
            if(!(previous.get(k) instanceof JsonArray entries)){published.remove(k);continue;}
            var sent=published.computeIfAbsent(k,ignored->new HashSet<>());
            sent.addAll(entries.asList());
        }
        if(previous.get("goal") instanceof JsonObject goal)for(String name:List.of("historicalRecall","stageHistory","stageResults")){
            if(goal.get(name) instanceof JsonArray entries)
                published.computeIfAbsent("goal."+name,ignored->new HashSet<>()).addAll(entries.asList());
        }
        turns=frame.reset()?1:turns+1;
        measured=(reply.usage().get("inputTokens") instanceof Number n && n.intValue()>0?n.intValue():frame.estimated())
                +estimate(reply.content());
    }
    void clear(){published.clear();prefix=List.of();previous=null;scope="";measured=turns=0;}
}
