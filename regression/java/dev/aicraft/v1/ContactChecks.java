package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ContactChecks {
    private ContactChecks(){
    }

    public static void main(String[] args){
        check("SOURCE_FACE_MISMATCH".equals(PlayerUse.SOURCE_FACE_MISMATCH),"mismatch code changed");
        check(PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,true,"NO_ROUTE"),"NO_ROUTE must qualify");
        check(PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,true,"NO_INTERACTION_STANCE"),"NO_INTERACTION_STANCE must qualify");
        check(PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,true,"SEARCH_BUDGET"),"SEARCH_BUDGET must qualify");
        check(PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,true,"NO_REACHABLE_ROUTE"),"NO_REACHABLE_ROUTE must qualify");
        check(!PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,true,"PROTECTED_TARGET"),"non-navigation failures must stay unchanged");
        check(!PlayerUse.sourceFaceMismatchScope("minecraft:bucket",true,false,"NO_INTERACTION_STANCE"),"implicit face must stay unchanged");
        check(!PlayerUse.sourceFaceMismatchScope("minecraft:water_bucket",false,true,"NO_INTERACTION_STANCE"),"placing water must stay unchanged");
        check(!PlayerUse.sourceFaceMismatchScope("minecraft:lava_bucket",false,true,"NO_INTERACTION_STANCE"),"placing lava must stay unchanged");
        check(!PlayerUse.sourceFaceMismatchScope("minecraft:glass_bottle",true,true,"NO_INTERACTION_STANCE"),"bottle behavior must stay unchanged");

        List<Integer> stance=List.of(12,64,-4);
        Map<String,Object> navigation=new LinkedHashMap<>();
        navigation.put("code","NO_INTERACTION_STANCE");
        Map<String,Object> facts=PlayerUse.sourceFaceMismatch(true,false,"north","up",stance,navigation);
        check(facts!=null,"unrestricted-only contact must report mismatch");
        check(Set.of("requestedFace","availableFace","stance","advice","navigation").equals(facts.keySet()),"mismatch facts keys changed");
        check("north".equals(facts.get("requestedFace")),"requested face was not preserved");
        check("up".equals(facts.get("availableFace")),"available face was not preserved");
        check(facts.get("stance")==stance,"stance was not preserved");
        check(facts.get("navigation")==navigation,"navigation evidence was not preserved");
        Object advice=facts.get("advice");
        check(advice instanceof String&&!((String)advice).isBlank(),"advice must be a non-empty string");
        check(((String)advice).contains("省略face"),"advice must suggest omitting face");
        check(PlayerUse.sourceFaceMismatch(false,false,"north","up",stance,navigation)==null,"unrestricted miss must not report mismatch");
        check(PlayerUse.sourceFaceMismatch(false,true,"north","up",stance,navigation)==null,"restricted hit without unrestricted hit must not report mismatch");
        check(PlayerUse.sourceFaceMismatch(true,true,"north","up",stance,navigation)==null,"restricted hit must not report mismatch");
    }

    private static void check(boolean condition,String message){
        if(!condition)throw new AssertionError(message);
    }
}
