package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.regex.*;
import java.util.function.Function;
import static dev.aicraft.v1.Warehouse.get;

/** Only accept complete, unambiguous orders. No fuzzy matching of quantities or endpoints. */
final class FetchOrder {
    private static final String NUMBER="(?:[0-9]{1,6}|[一二两三四五六七八九十百千万零〇]{1,10})";
    private static final Pattern START=Pattern.compile("^(?:请|麻烦)?(?:帮我|给我)?(?:再)?(?:(?:去|到|从|在)(.{1,80}?)(?:那里|那边|里|中)?)?(?:再)?(?:取出|拿出|拿来|取来|拿回|取回|拿|取|来|给我)(.+)$");
    private static final Pattern PART=Pattern.compile("("+NUMBER+"(?:\\.5)?|半)(满盒|盒|组|个|块|件|根|颗|份|只|枚|把)?");
    private static final Pattern COORD=Pattern.compile("([+-]?\\d{1,8})[,， ]+([+-]?\\d{1,5})[,， ]+([+-]?\\d{1,8})(?:的)?(?:箱子|木桶|容器)?");
    static int number(String n){
        if(n.matches("\\d+"))return Integer.parseInt(n);
        int total=0,part=0,last=0;
        for(char c:n.replace('两','二').replace('〇','零').toCharArray()){
            int d="零一二三四五六七八九".indexOf(c);
            if(d>=0){last=d;continue;}
            if(c=='万'){total=(part+last)*10000;part=last=0;continue;}
            int unit=switch(c){case '十'->10;case '百'->100;case '千'->1000;default->throw new IllegalArgumentException();};
            part+=(last==0?1:last)*unit;last=0;
        }
        return total+part+last;
    }
    record Quantity(int boxes,int stacks,int pieces,int halves,String item){}
    static Quantity quantity(String raw){
        String rest=raw.replaceFirst("^("+NUMBER+")半盒","$1盒半").replaceFirst("^半个?盒","半盒");
        int boxes=0,stacks=0,pieces=0,halves=0;
        for(int i=0;i<4;i++){
            var part=PART.matcher(rest);
            if(!part.lookingAt()){if(i==0)return null;break;}
            String digits=part.group(1),unit=part.group(2);
            int n=digits.equals("半")?0:number(digits.replace(".5",""));
            boolean half=digits.equals("半")||digits.endsWith(".5");
            rest=rest.substring(part.end());
            if("盒".equals(unit)||"满盒".equals(unit)){
                boxes+=n;if(half)halves++;
                if(rest.startsWith("半")){halves++;rest=rest.substring(1);}
            }else if(half)return null;
            else if("组".equals(unit))stacks+=n;
            else {pieces+=n;break;}
            rest=rest.replaceFirst("^(?:加|又|和|零|\\+)","");
        }
        return new Quantity(boxes,stacks,pieces,halves,rest.replaceFirst("^的",""));
    }
    static JsonObject parse(String raw,Knowledge knowledge,MachineRuntime machines,Deque<JsonObject> history,String dimension){
        return parse(raw,knowledge::itemId,machines::resolveId,s->AssemblyStation.stack(s).getMaxStackSize(),history,dimension);
    }
    static JsonObject parse(String raw,Function<String,String> resolve,Function<String,String> machine,
                            java.util.function.ToIntFunction<String> size,Deque<JsonObject> history,String dimension){
        if(raw.length()>240)return null;
        String s=raw.strip().replaceAll("[。！!]+$","").replaceAll("\\s+"," ").replaceFirst("^新任务[：:]\\s*","");
        String[] pair=s.split("[,， ]*(?:放入|放到|放进|存入|存到|送到|交到)\\s*",2);
        String order=pair[0].replace(" ","");
        boolean loose=order.matches(".*(?:散装|散货)(?:交付|给我)?$");
        boolean keep=order.matches(".*(?:先拿着|先留着|不用给我|留在背包)$");
        boolean toss=order.matches(".*(?:扔给我|丢给我)$");
        order=order.replaceFirst("[,，]?(?:先拿着|先留着|不用给我|留在背包|(?:散装|散货)?(?:交付|交给我|带给我|给我|扔给我|丢给我)|散装|散货)$","");
        var m=START.matcher(order);
        if(!m.matches())return null;
        try{
            var a=new JsonObject();
            String want=m.group(2);
            var q=quantity(want);
            if(q==null)return null;
            var last=history.peekFirst();
            boolean previous=last!=null&&get(last,"tool","").equals("logistics.fetch");
            boolean again=order.startsWith("再")||order.startsWith("帮我再");
            String name=q.item();
            if(name.isBlank()&&(!again||!previous))return null;
            String item=name.isBlank()&&again&&previous?get(last,"item",""):resolve.apply(Set.of("空盒","空潜影盒","空的潜影盒").contains(name)?"minecraft:shulker_box":name);
            int max=size.applyAsInt(item);
            long count=(long)q.boxes()*27*max+(long)q.halves()*27*max/2+(long)q.stacks()*max+q.pieces();
            if(item.equals("minecraft:air")||count<1||count>100000||q.boxes()>0&&loose||q.halves()>0&&max%2!=0)return null;
            a.addProperty("item",item);a.addProperty("amount",count);a.addProperty("boxes",q.boxes());
            if(m.group(1)!=null)a.addProperty("source",machine.apply(m.group(1)));
            else history.stream().limit(5).filter(row->get(row,"tool","").equals("logistics.fetch")
                &&get(row,"item","").equals(item)&&row.has("source")).findFirst().ifPresent(row->a.add("prefer",row.get("source")));
            String mode=keep?"keep":toss?"toss":"player";
            if(pair.length==2){
                if(keep||toss||pair[1].isBlank())return null;
                var dest=pair[1].strip();
                var coords=COORD.matcher(dest);
                if(coords.matches()){
                    mode="container";a.addProperty("dimension",dimension);
                    a.add("pos",AICraft.JSON.toJsonTree(List.of(Integer.parseInt(coords.group(1)),Integer.parseInt(coords.group(2)),Integer.parseInt(coords.group(3)))));
                }else if(!Set.of("我","我背包","我的背包").contains(dest)){
                    String[] target=dest.split("[/／]",2);
                    mode="machine";a.addProperty("destination",machine.apply(target[0]));
                    if(target.length==2)a.addProperty("zone",target[1]);
                }
            }else if(previous&&again&&!keep&&!toss&&!s.contains("给我")&&get(last,"delivery","").equals("container")&&last.has("pos")){
                mode="container";a.add("pos",last.get("pos"));a.add("dimension",last.get("dimension"));
            }
            a.addProperty("delivery",mode);
            if(loose)a.addProperty("loose",true);
            return a;
        }catch(IllegalArgumentException|IllegalStateException invalid){return null;}
    }
}
