package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;

/** Ordinary vanilla equipment grouped by interchangeable function. Exact orders stay exact. */
final class Kit {
    private static final List<String> TIERS=List.of("wooden","stone","copper","iron","diamond","netherite");
    private static final Set<String> ROLES=Set.of("axe","pickaxe","hoe","shovel","sword");
    private record Tool(int slot,String id,String role,int tier,int remaining,boolean special) {}
    private static String role(String id){
        if(!id.startsWith("minecraft:"))return "";
        String[] parts=id.substring(10).split("_",2);
        return parts.length==2&&TIERS.contains(parts[0])&&ROLES.contains(parts[1])?parts[1]:"";
    }
    private static int rank(String id){return TIERS.indexOf(id.substring(10,id.indexOf('_')));}
    private static List<Tool> tools(RobotBody body){
        var out=new ArrayList<Tool>();
        var inv=body.player().getInventory();
        for(int i=0;i<36;i++){
            var s=inv.getItem(i);
            if(s.isEmpty()||body.cargoSlot().test(i)||PortableStorage.reserved(s))continue;
            String id=WorldAccess.item(s),use=role(id);
            if(use.isEmpty())continue;
            var plain=s.copy();plain.setDamageValue(0);
            out.add(new Tool(i,id,use,rank(id),s.getMaxDamage()-s.getDamageValue(),!CraftBatch.usable(plain)));
        }
        return out;
    }
    static boolean surplus(RobotBody b,int slot){
        var list=tools(b);
        for(var old:list)if(old.slot==slot&&!old.special){
            for(var other:list)if(other.role.equals(old.role)&&other.slot!=slot&&!other.special&&other.remaining>=48
                    &&(other.tier>old.tier&&other.remaining>=Math.min(160,old.remaining)
                    ||other.tier==old.tier&&(other.remaining>old.remaining||other.remaining==old.remaining&&other.slot<slot)))return true;
        }
        return false;
    }
    static Object facts(RobotBody b){
        var out=new TreeMap<String,List<String>>();
        for(var tool:tools(b))out.computeIfAbsent(tool.role,k->new ArrayList<>()).add(
                tool.id.substring(10)+" #"+tool.slot+" 耐久"+tool.remaining+(tool.special?" 特殊":""));
        return out;
    }
    static String playerText(JsonObject g){
        var s=new StringBuilder(Warehouse.get(g,"instruction",""));
        if(g.has("updates"))for(var u:g.getAsJsonArray("updates"))s.append(" ").append(Warehouse.get(u.getAsJsonObject(),"text",""));
        return s.toString();
    }
    static boolean dropRequested(JsonObject goal){
        String order=playerText(goal);
        if(order.matches("(?is).*(不|别|禁止|避免|防止|不能|勿|never|not|don't).{0,8}(扔|丢|抛|投掷|drop|throw|toss).*"))return false;
        return order.matches("(?is).*(扔|丢弃|丢给|丢到|丢出|丢在|抛|投掷|\\b(drop|throw|toss)\\b).*");
    }
    // Reject redundant bootstrap work only for freely delegated survival. Never substitute a delivery.
    static Map<String,String> unnecessary(RobotBody b,JsonObject g,JsonObject args){
        if(!(args.get("targets") instanceof JsonObject targets)||targets.size()!=1||g.has(TaskPlan.FIELD)||g.has(DeliveryProof.FIELD)
            ||g.has("transfer")||g.has("action")||g.has("learning")&&g.get("learning").getAsBoolean())return Map.of();
        String order=playerText(g);
        if(order.matches("(?is).*(木|石|铜|铁|工具|武器|镐|斧|锹|铲|锄|剑|套装|备用|备份|合成|制作|交付|收集|给我|craft|wood|stone|sword|axe|hoe|shovel|tool).*"))return Map.of();
        var result=new TreeMap<String,String>();
        for(var entry:targets.entrySet()){
            String id=entry.getKey();if(!id.contains(":"))id="minecraft:"+id;
            String kind=role(id);
            if(kind.isEmpty()||rank(id)>1||!entry.getValue().isJsonPrimitive()||!"1".equals(entry.getValue().getAsString()))continue;
            for(var other:tools(b))if(kind.equals(other.role)&&other.tier>rank(id)&&other.remaining>=64&&!other.special)
                result.put(id,other.id);
        }
        return result;
    }
}
