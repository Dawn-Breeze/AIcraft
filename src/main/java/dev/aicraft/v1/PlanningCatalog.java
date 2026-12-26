package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The model's default shortlist and on-demand index. The execution registry stays independent. */
final class PlanningCatalog {
    private record ManagementTool(String description, List<String> required, List<String> optional) {
        Tools.PromptTool brief() { return new Tools.PromptTool(Tools.brief(description),required); }
    }
    private record Match(String id,String summary,List<String> required,Integer active) {}
    private record Ranked(Match match,int score) {}

    private static final Set<String> COMMON=Set.of(EmergencyInput.TOOL,
            "world.lava_survey","world.descend","world.excavate","world.cast_obsidian","facility.recover","pack.clean","pack.organize","world.fish","world.use_item","world.traverse","body.set_spawn","world.open_loot","combat.attack","combat.shoot",
            "catalog.search","catalog.describe","detail.read",
            "body.status","pack.portable_inventory","pack.portable_move","pack.count","pack.equip","pack.drop","pack.give","world.sweep","body.wait","companion.move","combat.engage","combat.clear","machine.assemble","machine.stock","machine.list","logistics.fetch","machine.withdraw","machine.deposit","machine.run","machine.feed","stock.query","pack.service",
            "world.block","world.find","world.entities","world.collect","world.goto","world.act","world.locate_biome",
            ResourceGoal.TOOL,"items.obtain","trade.buy","mine.prospect","route.go","route.list","travel.go","memory.recall",
            "inventory.inspect","inventory.take","inventory.put","inventory.move","inventory.transfer",
            "knowledge.lookup","knowledge.consult","knowledge.read","knowledge.recipes",
            "craft.plan","craft.execute","build.faces","build.place_on","supply.plan","supply.status","schematic.inspect","schematic.verify");

    private static final Map<String,ManagementTool> MANAGEMENT=Map.ofEntries(
            Map.entry("catalog.search",new ManagementTool("按用途、工具 ID 或存档技能名称查找入口。可搜索教学、红石、箱子补货等主题。",List.of("query"),List.of("limit"))),
            Map.entry("catalog.describe",new ManagementTool("查看指定工具完整说明和参数，也可查存档技能摘要。",List.of("id"),List.of())),
            Map.entry("detail.read",new ManagementTool("分页读取当前任务某个作业的完整回执。",List.of("job"),List.of("offset"))),
            Map.entry("recovery.read",new ManagementTool("分页读取中断后的现场复核证据。",List.of(),List.of("offset"))),
            Map.entry("task.update",new ManagementTool("按修订号分页读取玩家对当前任务的补充。",List.of("revision"),List.of("offset"))),
            Map.entry("skills.save",new ManagementTool("保存一组可复用的存档操作步骤。steps 每项含 tool、args 和可选 expect:{field,value}，字段路径以 / 分隔，参数引用 {$arg:名称}。",
                    List.of("id","description","params","steps"),List.of("guide"))),
            Map.entry("skills.study",new ManagementTool("把玩家教学或已验证经验写入存档技能。source=taught 保存教学并启用，source=observed 以真实已验证 job 保存候选。guide 写清适用地点、前提、操作、验收及停止条件，可传机器方块坐标 machine 绑定现场。",
                    List.of("id","description","guide","source"),List.of("job","machine","params","steps"))),
            Map.entry("skills.read",new ManagementTool("读取存档技能的完整定义和版本。",List.of("id"),List.of("revision"))),
            Map.entry("skills.reload",new ManagementTool("重新加载这个世界的技能文件。",List.of(),List.of())),
            Map.entry("skills.activate",new ManagementTool("启用指定存档技能版本，版本0表示停用。",List.of("id","revision"),List.of())),
            Map.entry("skills.run",new ManagementTool("按指定版本执行存档技能或读取指南，执行步骤时传 inputs。已启用技能也可直接用 local.<id> 调用。",
                    List.of("id"),List.of("revision","inputs"))));

    private static final Set<String> CORE=Set.of(EmergencyInput.TOOL,"world.lava_survey","world.descend","world.excavate","world.cast_obsidian","world.traverse","world.interact","world.await","world.fish","world.act",
            "world.use_item","world.find","world.goto","world.collect","world.sweep","route.go",
            "items.obtain",ResourceGoal.TOOL,"mine.prospect","craft.execute","pack.organize","pack.equip",
            "inventory.put","inventory.take","catalog.describe","catalog.search","detail.read");
    // Keep descriptions independent of the live scene. Changes to the goal can expand the
    // relevant subset without making the executor dependent on a particular prompt view.
    static void expose(JsonObject envelope,Tools tools,Map<String,Tools.PromptTool> available,
                       Map<String,Tools.PromptTool> shortlist,List<String> relevant) {
        var index=new java.util.TreeMap<String,String>();
        available.forEach((id,tool)->index.put(id,tool.summary()));
        MANAGEMENT.forEach((id,tool)->index.put(id,tool.brief().summary()));
        var expanded=new java.util.TreeMap<String,Object>();
        var names=new java.util.TreeSet<>(shortlist.keySet());
        names.addAll(CORE);
        for(String name:names){
            if(CORE.contains(name)||relevant.stream().anyMatch(name::startsWith)){
                var spec=available.containsKey(name)?tools.describe(name):describe(name);
                if(spec==null)continue;
                expanded.put(name,new java.util.TreeMap<>(spec));
            }else expanded.put(name,shortlist.get(name));
            index.remove(name);
        }
        envelope.add("toolIndex",AICraft.JSON.toJsonTree(index));
        envelope.add("tools",AICraft.JSON.toJsonTree(expanded));
    }

    static Map<String,Tools.PromptTool> common(Tools tools,JsonObject goal) {
        var entries=new LinkedHashMap<String,Tools.PromptTool>();
        tools.planningCatalog().forEach((name,tool) -> { if (COMMON.contains(name)) entries.put(name,tool); });
        for (var name : List.of("catalog.search","catalog.describe","detail.read")) entries.put(name,MANAGEMENT.get(name).brief());
        if (goal.has("action")) entries.put("recovery.read",MANAGEMENT.get("recovery.read").brief());
        if (goal.has("updatesFrom")) entries.put("task.update",MANAGEMENT.get("task.update").brief());
        return entries;
    }

    static Map<String,Object> describe(String id) {
        var tool=MANAGEMENT.get(id.equals("history.receipt")?"detail.read":id);
        return tool==null ? null : Map.of("description",tool.description(),"required",tool.required(),"optional",tool.optional());
    }

    static Work.Receipt search(Tools tools,SkillBook skills,JsonObject args) {
        String query=Tools.string(args,"query",80).toLowerCase(Locale.ROOT);
        int limit=args.has("limit")?Tools.integer(args.get("limit"),"limit",1,12):6;
        var terms=searchTerms(query);
        var descriptions=tools.descriptions();
        var matches=new ArrayList<Ranked>();
        tools.planningCatalog().forEach((id,tool) ->
                add(matches,id,tool.summary(),descriptions.get(id),tool.required(),null,query,terms));
        MANAGEMENT.forEach((id,tool) ->
                add(matches,id,tool.brief().summary(),tool.description(),tool.required(),null,query,terms));
        var saved=AICraft.JSON.toJsonTree(skills.describe()).getAsJsonObject();
        for (var entry : saved.entrySet()) {
            var definition=entry.getValue().getAsJsonObject();
            String description=definition.get("description").getAsString();
            add(matches,"local."+entry.getKey(),Tools.brief(description),description,
                    List.copyOf(definition.getAsJsonObject("parameters").keySet()),
                    definition.get("active").getAsInt(),query,terms);
        }
        var results=matches.stream().sorted(Comparator.comparingInt(Ranked::score).reversed()
                .thenComparing(row -> row.match().id())).limit(limit).map(Ranked::match).toList();
        return Work.Receipt.verified(Map.of("query",query,"matched",matches.size(),"results",results));
    }

    private static void add(List<Ranked> matches,String id,String summary,String description,List<String> required,
                            Integer active,String query,Set<String> terms) {
        String text=description.toLowerCase(Locale.ROOT);
        int score=id.equals(query)?160:id.startsWith(query)?90:id.contains(query)?65:text.contains(query)?45:0;
        int hits=0;
        for (String term : terms) {
            if (id.contains(term) || text.contains(term)) hits++;
        }
        if (score==0 && hits*2<terms.size()) return;
        score+=hits*3;
        if (score>0) matches.add(new Ranked(new Match(id,summary,required,active),score));
    }

    private static Set<String> searchTerms(String query) {
        var terms=new java.util.LinkedHashSet<String>();
        for (String part : query.split("[\\s,，、/]+")) {
            if (part.isBlank()) continue;
            if (part.codePointCount(0,part.length())<3 || !part.matches("\\p{IsHan}+")) {
                terms.add(part);
                continue;
            }
            int[] letters=part.codePoints().toArray();
            for (int i=0;i+1<letters.length;i++) terms.add(new String(letters,i,2));
        }
        return terms;
    }
}
