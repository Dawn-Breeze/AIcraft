package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;

/** Rolling token-weighted provider observations. Prefix length is only a local diagnostic. */
final class CacheUsage {
    private String previous="",task="";
    int prefix(String id,List<Map<String,String>> messages){
        String now=messages.stream().map(m->m.get("role")+"|"+m.get("content")).collect(java.util.stream.Collectors.joining("|"));
        int i=0;
        if(task.equals(id))while(i<previous.length() && i<now.length() && previous.charAt(i)==now.charAt(i))i++;
        task=id;previous=now;
        return i;
    }
    static boolean warm(JsonObject g){
        var w=g.getAsJsonArray("cacheWindow");
        if(w==null || w.size()<4)return false;
        long hits=0,total=0;
        for(var sample:w){var pair=sample.getAsJsonArray();hits+=pair.get(0).getAsLong();total+=pair.get(1).getAsLong();}
        return total>0 && hits*100>=total*95 && total-hits<=2400L*w.size();
    }
    static void record(JsonObject g,Map<String,Object> data,boolean snapshot){
        for(String field:List.of("inputTokens","outputTokens","reasoningTokens","cacheReadTokens","cacheWriteTokens","cacheMissTokens"))
            if(data.get(field) instanceof Number n)TaskPlan.count(g,field,n.longValue());
        if(!(data.get("inputTokens") instanceof Number input)||input.longValue()<=0){
            if(Boolean.TRUE.equals(data.get("received")))g.remove("cacheWindow");
            return;
        }
        if(!(data.get("cacheReadTokens") instanceof Number hit)||hit.longValue()>input.longValue()||hit.longValue()<0){
            g.remove("cacheWindow");return;
        }
        TaskPlan.count(g,"cacheMeasuredInput",input.longValue());
        TaskPlan.count(g,"cacheMeasuredHits",hit.longValue());
        String kind=snapshot?"snapshot":"delta";
        TaskPlan.count(g,kind+"Input",input.longValue());
        TaskPlan.count(g,kind+"Hits",hit.longValue());
        data.put("snapshot",snapshot);
        var w=g.getAsJsonArray("cacheWindow");
        if(w==null)g.add("cacheWindow",w=new JsonArray());
        w.add(AICraft.JSON.toJsonTree(List.of(hit.longValue(),input.longValue())));
        while(w.size()>12)w.remove(0);
        long recent=0,total=0;
        for(var sample:w){var pair=sample.getAsJsonArray();recent+=pair.get(0).getAsLong();total+=pair.get(1).getAsLong();}
        data.put("windowCachePercent",Math.round(10000.0*recent/total)/100.0);
        data.put("cacheWarm",warm(g));
        data.put("uncachedInputTokens",input.longValue()-hit.longValue());
    }
}
