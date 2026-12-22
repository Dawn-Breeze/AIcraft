package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.regex.Pattern;

/** Rebuildable per-world index. Never feeds completion, permissions or job replay. */
final class Continuity {
    private record Note(long seq,String task,String dimension,String kind,String text,Set<String> terms){}
    private final Map<String,Note> notes=new LinkedHashMap<>();
    private final Map<String,Note> strategies=new LinkedHashMap<>();
    private final Map<String,Note> observations=new LinkedHashMap<>();
    private final Map<String,Note> sites=new LinkedHashMap<>();
    private static final Pattern TOKENS=Pattern.compile("[a-z0-9_:./-]+|[\\p{IsHan}]+");
    private static Set<String> terms(String text){
        var found=new HashSet<String>();
        var matcher=TOKENS.matcher(text.toLowerCase(Locale.ROOT));
        while(matcher.find()){
            String token=matcher.group();
            if(Character.isIdeographic(token.codePointAt(0))){
                for(int i=1;i<token.length();i++)found.add(token.substring(i-1,i+1));
            }else if(token.length()>1)found.add(token);
        }
        return found;
    }
    private static String clip(String s,int max){
        if(s.length()<=max)return s;
        return s.substring(0,Character.isHighSurrogate(s.charAt(max-1))?max-1:max)+"…";
    }
    private static String str(JsonObject o,String k){
        return o!=null&&o.get(k) instanceof JsonPrimitive p?p.getAsString():"";
    }
    private static void put(Map<String,Note> index,String key,Note value,int limit){
        index.remove(key);
        index.put(key,value);
        if(index.size()>limit)index.remove(index.keySet().iterator().next());
    }
    void observe(JsonObject row,String kind,JsonObject data){
        long seq=row.get("seq").getAsLong();
        String task=str(row,"task"),dim=str(data,"dimension");
        if(kind.equals("job/reconciled")&&"abandoned_unknown".equals(str(data,"outcome"))){
            String text=str(data,"tool")+" "+clip(String.valueOf(data.get("args")),130)+" 中断，影响范围未知";
            put(notes,task+text,new Note(seq,task,dim,"risk",text,terms(text)),512);
            return;
        }
        if(kind.equals("world/placement")){
            observations.remove(dim+data.get("pos"));
            sites.remove(dim+data.get("pos"));
            return;
        }
        if(kind.equals("model/decision")&&data.get("decision") instanceof JsonObject decision
                &&decision.get("project") instanceof JsonObject plan){
            String strategy=str(plan,"method");
            if(strategy.isBlank())return;
            String text=clip(strategy,150)+" "+clip(str(decision,"checkpoint"),110);
            put(strategies,task+strategy,new Note(seq,task,"","proposal",text,terms(text)),512);
            return;
        }
        if(kind.equals("body/death")||kind.equals("job/interrupted")){
            String text=kind+" "+data.get("feet")+" "+str(data,"tool")+" "+str(data,"reason");
            put(notes,task+text,new Note(seq,task,dim,"risk",clip(text,180),terms(text)),512);
            return;
        }
        if(!kind.equals("tool/result")||!(data.get("receipt") instanceof JsonObject receipt)
                ||!(data.get("args") instanceof JsonObject args))return;
        String tool=str(data,"tool");
        if(!"verified".equals(str(receipt,"state"))){
            String text=tool+" "+str(receipt,"code")+" "+clip(args.toString(),100);
            put(notes,task+text,new Note(seq,task,dim,"failure",text,terms(text)),512);
            return;
        }
        if(!(receipt.get("evidence") instanceof JsonObject ev))return;
        if(!str(ev,"dimension").isBlank())dim=str(ev,"dimension");
        if((tool.equals("world.find")||tool.equals("world.tally"))&&ev.get(tool.equals("world.find")?"results":"nonEmpty") instanceof JsonArray found){
            for(var entry:found)if(entry instanceof JsonObject block&&block.get("position") instanceof JsonArray hit
                    &&!str(block,"block").isBlank()){
                String key=dim+hit;
                String text=str(block,"block")+" "+hit;
                if(sites.containsKey(key)&&sites.get(key).text.equals(text))continue;
                sites.remove(key);
                put(observations,key,new Note(seq,task,dim,"observed",text,terms(text)),1024);
            }
        }
        boolean place=tool.equals("build.place_on")||tool.equals("world.act")&&str(args,"op").equals("place");
        boolean read=tool.equals("world.block");
        var detail=ev.get("detail") instanceof JsonObject child?child:ev;
        JsonElement pos=read?ev.get("position"):detail.has("target")?detail.get("target"):args.get("pos");
        if(pos instanceof JsonArray coords&&coords.size()==3&&!dim.isEmpty()){
            String key=dim+coords;
            if(tool.equals("world.act")&&str(args,"op").equals("break")){
                sites.remove(key);
                observations.remove(key);
            }
            if(place||read){
                String block=read?str(ev,"block"):str(detail,"targetBlock");
                if(!read&&block.isEmpty())block=str(args,"item");
                if(block.isEmpty())return;
                observations.remove(key);
                if(block.equals("minecraft:air"))sites.remove(key);
                else{
                    String text=block+" "+coords;
                    if(read&&sites.containsKey(key)&&sites.get(key).kind.equals("placed")&&sites.get(key).text.equals(text))return;
                    if(read)sites.remove(key);
                    put(place?sites:observations,key,new Note(seq,task,dim,place?"placed":"observed",text,terms(text)),place?2048:1024);
                }
            }
        }
        if(!place&&!read&&data.get("effect") instanceof JsonPrimitive effect&&effect.getAsBoolean()){
            String text=tool+" "+clip(args.toString(),135)+" @"+str(data,"feetAfter");
            put(notes,task+text,new Note(seq,task,dim,"effect",text,terms(text)),512);
        }
    }
    JsonArray recall(JsonObject goal,String dimension){
        String query=str(goal,"instruction")+" "+goal.get("project")+" "+str(goal,"checkpoint")
                +" "+goal.get("resumeHint")+" "+goal.get("lastError");
        if(goal.get("updates") instanceof JsonArray updates&&!updates.isEmpty())
            query+=" "+str(updates.get(updates.size()-1).getAsJsonObject(),"text");
        return search(str(goal,"id"),dimension,query,18,false);
    }
    JsonArray search(String task,String dimension,String text,int limit,boolean explicit){
        var query=terms(text);
        // Link a material or coordinate mentioned in a related strategy to spatial evidence.
        var linked=new HashSet<String>();
        int strongest=1;
        for(var strategy:strategies.values()){
            if(!task.equals(strategy.task))continue;
            int overlap=0;
            for(var word:strategy.terms)if(query.contains(word))overlap++;
            if(overlap>=strongest){
                linked.clear();
                linked.addAll(strategy.terms);
                strongest=overlap;
            }
        }
        record Hit(Note note,int score){}
        var hits=new ArrayList<Hit>();
        for(var index:List.of(strategies,notes,sites,observations))for(var n:index.values()){
            if(!n.dimension.isEmpty()&&!dimension.equals(n.dimension))continue;
            int score=0;
            for(String term:n.terms)if(query.contains(term))score+=term.length()>4?5:1;
            if(!explicit&&(index==sites||index==observations))
                for(var term:n.terms)if(linked.contains(term))score+=2;
            if(score==0&&(explicit||!task.equals(n.task)))continue;
            hits.add(new Hit(n,score+(task.equals(n.task)?5:0)));
        }
        hits.sort(Comparator.comparingInt(Hit::score).thenComparingLong(h->h.note.seq).reversed());
        var out=new JsonArray();
        var counts=new HashMap<String,Integer>();
        int remaining=1850;
        for(var hit:hits){
            if(out.size()>=limit)break;
            Note n=hit.note;
            int cap=explicit?limit:switch(n.kind){case "placed"->10;case "proposal","observed"->2;default->1;};
            if(counts.getOrDefault(n.kind,0)>=cap)continue;
            String line="#"+n.seq+" "+n.kind+" "+(task.equals(n.task)?"":"otherTask ")+n.text;
            if(line.length()>remaining)continue;
            out.add(line);
            counts.merge(n.kind,1,Integer::sum);
            remaining-=line.length()+3;
        }
        return out;
    }
}
