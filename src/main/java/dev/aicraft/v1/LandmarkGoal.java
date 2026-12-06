package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.regex.Pattern;

/** Completion conditions for an explicit request to name a place. */
record LandmarkGoal(String name,boolean arrival) {
    private static final Pattern NAME=Pattern.compile(
            "^(?:请\\s*)?(?:(?:记住|记下|标记|登记)(?:一下)?[，,：:\\s]*.{1,32}?(?:就是|叫作|叫做|叫|命名为|标记为|记作|是)|把.{1,32}?(?:命名为|标记为|登记为|记作|记为))\\s*[“\"「]?([^，,。；;！!？?\\n“”\"「」]{1,48})[”\"」]?(?=[，,。；;！!？?]|$)");
    private static final Pattern ARRIVAL=Pattern.compile("(?:站到|站上|站在|走到|飞到|抵达|到达|走过去|飞过去)");

    static LandmarkGoal from(String text) {
        var match=NAME.matcher(text.strip());
        if (!match.find()) return null;
        String name=match.group(1).strip();
        if (name.isEmpty()) return null;
        return new LandmarkGoal(name,ARRIVAL.matcher(text.substring(match.end())).find());
    }

    static boolean sameStand(JsonObject mark,JsonObject standing) {
        return mark!=null && standing!=null && mark.has("dimension") && mark.has("feet")
                && mark.get("dimension").equals(standing.get("dimension"))
                && mark.get("feet").equals(standing.get("feet"));
    }
}
