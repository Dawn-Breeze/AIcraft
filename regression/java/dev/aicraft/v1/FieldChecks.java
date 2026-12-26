package dev.aicraft.v1;

import com.google.gson.*;

public final class FieldChecks {
    static JsonObject obj(String raw){return JsonParser.parseString(raw).getAsJsonObject();}
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    static void reject(Runnable action,String cause){
        try{action.run();throw new AssertionError("accepted "+cause);}
        catch(IllegalArgumentException e){require(e.getMessage().startsWith(cause));}
    }
    public static void main(String[] args){
        var range=obj("{}");
        ResourceGoal.defaults(range,"minecraft:diamond",120,-64,319,true);
        require(range.get("minY").getAsInt()<0&&range.get("maxY").getAsInt()<=16);
        range=obj("{minY:48,maxY:65}");
        ResourceGoal.defaults(range,"minecraft:diamond",120,-64,319,true);
        require(range.equals(obj("{minY:48,maxY:65}")));
        range=obj("{maxY:-50}");
        ResourceGoal.defaults(range,"minecraft:coal",90,-64,319,true);
        require(range.get("minY").getAsInt()<=-50);
        range=obj("{}");
        ResourceGoal.defaults(range,"minecraft:diamond",90,0,127,false);
        require(range.equals(obj("{minY:42,maxY:114}")));
        var g=obj("{id:q,updates:[],project:{ordered:true,milestones:[harvest,store]}}");
        var before=g.deepCopy();
        reject(()->ProjectPlan.prepare(g,obj("{checkpoint:retry,project:{milestones:[store]}}"),obj("{}"),id->null),"ORDERED_STAGE_PENDING");
        reject(()->ProjectPlan.checkOrder(g,null,null,true,null),"ORDERED_STAGES_REMAIN");
        var next=ProjectPlan.prepare(g,obj("{checkpoint:work,project:{method:alternate}}"),obj("{}"),id->null);
        require(g.equals(before)&&next.get("milestones").equals(g.getAsJsonObject("project").get("milestones")));
        var verified=obj("{seq:45,data:{tracked:q,job:work,intentRevision:0,tool:manual,receipt:{state:verified}}}");
        var advance=obj("{checkpoint:ready,project:{achieved:work}}");
        next=ProjectPlan.prepare(g,advance,obj("{}"),id->verified);
        require(next.getAsJsonArray("milestones").size()==1&&g.equals(before));
        verified.getAsJsonObject("data").addProperty("intentRevision",1);
        reject(()->ProjectPlan.prepare(g,advance,obj("{}"),id->verified),"PROJECT_NEEDS_CURRENT_VERIFIED_JOB");
        require(g.equals(before));
    }
}
