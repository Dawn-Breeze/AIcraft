package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.function.Function;

/**
 * Optional, task-local planning notes. Never an authorization, executable queue,
 * fact source or alternative to TaskPlan.verify. Only one planner request is in
 * flight, and Partner fences its response by task and intent revision.
 */
final class ProjectPlan {
    static final String FIELD="project", BASE="projectBaseline";
    private static final String GUIDE="""
            长期探索或反复改道时，在 tool/goals/stages 同级附 "project":{"milestones":["当前成果","下一成果"],"checks":["当前步骤"],"exit":"阶段退出条件","method":"做法"}。之后只传变动字段。清单列待办，各至多8项，每项96字，首项当前，数组整换。暂离用 detour 写原因和返回条件，自动记下离开点，恢复传空串。完成首项里程碑传 project.achieved 为本任务对应的已验证 job，自动移除首项。最后完成直接 done 加证据。计划不作验收。最终目标可在行动前声明 objective.defeat 为须亲自击败的实体类型ID，objective.atDimension 为结算时所在维度ID。
            用户明确指定先后顺序时，按原意列出全部必需成果作为 milestones，并在首次声明时设 project.ordered=true。若首项为物品，附 objectiveScope="stage" 和 objective.items 完整数量，套装逐件列出。不得跳过未满足的首项，临时工作用 checks、method、detour，不改动顺序。完成用 achieved 逐项推进，可同时声明下一项阶段条件。最终一项仍按原任务验收。
            玩家补充后区分局部建议、临时支线和替换任务。在 project 内传 revisionMode。continue 表示沿用原方案，detour 表示先执行新支线，replace 表示目标已经替换。只续接描述，不能续接授权、旧动作或验收。未明确时保留历史供参考。
            resumeHint 保存暂离项目。临时困难解除时，先检查最新指令是否兼容，再把 next 原文作为 milestones 首项续接，结合 root 保留长期目的。priorRevision 只供参考，须按最新指令重新决定，禁止照搬旧动作或授权。
            project 可随 checkpoint 更新，复核时只传复核字段。长期项目的临时持有和生产量默认只作阶段目标 stageObjective，生产量按本阶段新增计；尽早声明可验证的最终 objective，原委托最终持有或生产要求须明确 objectiveScope="final"。仅真正离开当前项目时提供 detour。revisionMode 只用于尚未处理的玩家修订。按最新事实淘汰已失效前置步骤。achieved 须用直接证明首项的唯一回执，盘点用 pack.count，禁止借用无关作业。阶段完成后继续原委托，禁止把阶段物资当作整个任务的完成证据。
            """.strip();
    private static final Set<String> KEYS=Set.of("milestones","checks","exit","method","detour","achieved","revisionMode","ordered");
    private static final List<String> COUNTERS=List.of("requests","goalsMet","goalsBlocked","effects",
            "exceptions","executionTicks","objectiveAdvances","deaths","arrivals");

    private ProjectPlan(){}

    static void expose(JsonObject envelope,JsonObject goal){
        // Added after all existing snapshot fields. Never change the system or tool prefix.
        if(goal.has(FIELD)||goal.has("autonomous")&&goal.get("autonomous").getAsBoolean()
                ||GoalScheduler.metric(goal,"requests")>=8)
            envelope.addProperty("projectGuide",GUIDE);
    }

    private static JsonArray lines(JsonObject patch,String key){
        if(!(patch.get(key) instanceof JsonArray rows)||rows.size()>8)
            throw new IllegalArgumentException("PROJECT_EXPECTS_LIST "+key);
        var list=new JsonArray();
        for(var row:rows){
            if(!(row instanceof JsonPrimitive p)||!p.isString()||p.getAsString().isBlank()||p.getAsString().length()>96)
                throw new IllegalArgumentException("PROJECT_LINE_1_TO_96 "+key);
            var line=new JsonPrimitive(p.getAsString().strip());
            if(list.contains(line))throw new IllegalArgumentException("PROJECT_DUPLICATE "+key);
            list.add(line);
        }
        return list;
    }
    private static String first(JsonObject plan,String key){
        var rows=plan.getAsJsonArray(key);
        return rows==null||rows.isEmpty()?"":rows.get(0).getAsString();
    }

    // Prepare on a copy. A rejected tool or malformed batch must not change the live plan.
    static JsonObject prepare(JsonObject goal,JsonObject reply,JsonObject scene,Function<String,JsonObject> receipt){
        if(!reply.has(FIELD))return null;
        if(!(reply.get(FIELD) instanceof JsonObject patch)||patch.isEmpty()||!KEYS.containsAll(patch.keySet())
                ||!(reply.has("tool")||reply.has("goals")||reply.has("checkpoint"))||reply.has("done")||reply.has("ask")||reply.has("blocked")
                ||reply.has("reconcile")||reply.has("resumeTransfer")||reply.has("transferAmount")||reply.has("transferTo"))
            throw new IllegalArgumentException("PROJECT_WITH_TOOL_GOALS_OR_CHECKPOINT 仅传 milestones/checks/exit/method/detour/achieved/revisionMode/ordered");
        var old=goal.getAsJsonObject(FIELD);
        var plan=old==null?new JsonObject():old.deepCopy();
        if(patch.has("revisionMode")){
            String mode=Tools.string(patch,"revisionMode",12);
            if(old!=null&&old.has("ordered")||!Set.of("continue","detour","replace").contains(mode)||patch.has("achieved"))
                throw new IllegalArgumentException("PROJECT_REVISION_NOT_PENDING");
            var archive=goal.getAsJsonArray("projectStack");
            String revisionPrefix=goal.getAsJsonArray("updates").size()+"/";
            String resolved=Warehouse.get(goal,"projectRevisionMode","");
            boolean pending=!resolved.startsWith(revisionPrefix)&&archive!=null&&!archive.isEmpty()
                    &&archive.get(archive.size()-1).getAsJsonObject().has("priorRevision");
            if(!pending&&!(revisionPrefix+mode).equals(resolved))
                throw new IllegalArgumentException("PROJECT_REVISION_NOT_PENDING 删除 revisionMode，直接更新当前方案");
            if(pending&&mode.equals("continue")){
                plan=archive.get(archive.size()-1).getAsJsonObject().deepCopy();
                plan.remove("priorRevision");
                plan.remove("returnTo");
            }
            if(pending)plan.addProperty("_revisionMode",mode);
        }
        if(patch.has("ordered")){
            if(!Tools.bool(patch,"ordered")||!patch.has("milestones")||patch.has("achieved")
                    ||lines(patch,"milestones").size()<2)throw new IllegalArgumentException("ORDER_REQUIRES_MULTIPLE_MILESTONES");
            plan.addProperty("ordered",true);
        }
        String current=first(plan,"milestones");
        if(patch.has("achieved")){
            var job=Tools.string(patch,"achieved",64);
            if(goal.get("projectEvidence") instanceof JsonArray used&&used.contains(new JsonPrimitive(job)))
                throw new IllegalArgumentException("PROJECT_JOB_ALREADY_USED");
            var row=receipt.apply(job);
            if(current.isEmpty()||!verified(goal,row,job))
                throw new IllegalArgumentException("PROJECT_NEEDS_CURRENT_VERIFIED_JOB");
            checkEvidence(current,row.getAsJsonObject("data"));
            plan.getAsJsonArray("milestones").remove(0);
            var completed=plan.getAsJsonArray("completed");
            if(completed==null)plan.add("completed",completed=new JsonArray());
            if(!completed.isEmpty()&&row.get("seq").getAsLong()<=completed.get(completed.size()-1).getAsJsonObject().get("seq").getAsLong())
                throw new IllegalArgumentException("PROJECT_JOB_ALREADY_USED");
            var item=new JsonObject();
            item.addProperty("title",current);item.addProperty("job",job);item.add("seq",row.get("seq"));
            completed.add(item);
            if(completed.size()>8)completed.remove(0);
        }
        if(patch.has("milestones")){
            var proposed=lines(patch,"milestones");
            if(old!=null&&old.has("ordered")&&!proposed.equals(plan.get("milestones")))
                throw new IllegalArgumentException("ORDERED_STAGE_PENDING 保留原顺序，改用 detour 或 checks，凭 achieved 推进");
            plan.add("milestones",proposed);
        }
        if(plan.has("ordered")&&first(plan,"milestones").isEmpty())
            throw new IllegalArgumentException("ORDERED_FINAL_USE_DONE");
        if(patch.has("achieved")&&!patch.has("milestones")&&first(plan,"milestones").isEmpty()
                &&goal.get("projectStack") instanceof JsonArray stack&&!stack.isEmpty()){
            var suspended=stack.get(stack.size()-1).getAsJsonObject();
            if(!suspended.has("priorRevision"))plan.add("milestones",suspended.get("milestones").deepCopy());
        }
        String next=first(plan,"milestones");
        if(next.isEmpty())throw new IllegalArgumentException("PROJECT_NEEDS_ACTIVE_MILESTONE 最终完成直接用 done 和证据");
        if(!current.equals(next)){
            for(String key:List.of("checks","exit","method","detour","returnTo"))plan.remove(key);
        }else if(patch.has("achieved"))throw new IllegalArgumentException("PROJECT_EXPECTS_NEXT_MILESTONE");
        if(patch.has("checks"))plan.add("checks",lines(patch,"checks"));
        for(String key:List.of("exit","method","detour")){
            if(!patch.has(key))continue;
            if(new JsonPrimitive("").equals(patch.get(key))){
                plan.remove(key);
                if(key.equals("detour"))plan.remove("returnTo");
            }else{
                plan.addProperty(key,Tools.string(patch,key,128));
                if(key.equals("detour")&&!plan.has("returnTo")&&scene.has("feet")&&scene.has("dimension")){
                    var anchor=new JsonObject();
                    anchor.add("dimension",scene.get("dimension").deepCopy());
                    anchor.add("feet",scene.get("feet").deepCopy());
                    plan.add("returnTo",anchor);
                }
            }
        }
        return plan;
    }
    private static void checkEvidence(String title,JsonObject data){
        String tool=Warehouse.get(data,"tool","");
        var evidence=data.getAsJsonObject("receipt").get("evidence") instanceof JsonObject e?e:null;
        if(title.matches("(?is).*(pack[.]count|背包现有|核实持有|盘点背包|背包数量|库存核实|核验库存).*")){
            if(evidence==null||!"pack.count".equals(tool)||!evidence.has("item")||!evidence.has("count"))
                throw new IllegalArgumentException("PROJECT_NEEDS_PACK_COUNT");
            var item=java.util.regex.Pattern.compile("minecraft:[a-z0-9_./-]+").matcher(title);
            if(item.find()&&!item.group().equals(evidence.get("item").getAsString()))
                throw new IllegalArgumentException("PROJECT_ITEM_MISMATCH");
            var minimum=java.util.regex.Pattern.compile("(?:至少|现有|达到|>=)\\s*([0-9]+)").matcher(title);
            if(minimum.find()&&evidence.get("count").getAsInt()<Integer.parseInt(minimum.group(1)))
                throw new IllegalArgumentException("PROJECT_COUNT_SHORT");
        }
        if(title.matches("(?s).*(完成制作|完成合成|实际产出|新增生产).*")&&!data.has("produced"))
            throw new IllegalArgumentException("PROJECT_NEEDS_PRODUCTION");
        if(title.matches("(?s).*(抵达|到达|进入维度|返回据点).*")&&!tool.isEmpty()
                &&!"arrivals".equals(Warehouse.get(data,"activity",""))&&!Set.of("route.go","route.back","route.cross","route.resume").contains(tool)
                &&!Set.of("world.goto","travel.go","world.traverse").contains(tool))
            throw new IllegalArgumentException("PROJECT_NEEDS_ARRIVAL");
    }
    private static boolean verified(JsonObject goal,JsonObject row,String job){
        if(row==null||!row.has("seq")||!(row.get("data") instanceof JsonObject data)||data.has("returnFor")
                ||!job.equals(Warehouse.get(data,"job",""))||!goal.get("id").equals(data.get("tracked"))
                ||!data.has("intentRevision")||data.get("intentRevision").getAsInt()!=goal.getAsJsonArray("updates").size()
                ||!(data.get("receipt") instanceof JsonObject result)||!"verified".equals(Warehouse.get(result,"state","")))return false;
        var death=goal.getAsJsonObject("lastDeath");
        return death==null||!death.has("sequence")||row.get("seq").getAsLong()>death.get("sequence").getAsLong();
    }
    // Retain plans as data only. Never restore an old action, authorization or proof.
    private static void suspend(JsonObject goal,boolean revised){
        if(!(goal.get(FIELD) instanceof JsonObject prior))return;
        var stack=goal.getAsJsonArray("projectStack");
        if(stack==null)goal.add("projectStack",stack=new JsonArray());
        var saved=prior.deepCopy();
        saved.remove("completed");
        if(revised)saved.addProperty("priorRevision",true);
        for(int i=stack.size()-1;i>=0;i--)
            if(first(stack.get(i).getAsJsonObject(),"milestones").equals(first(saved,"milestones")))stack.remove(i);
        stack.add(saved);
        if(stack.size()>12)stack.remove(1);
        hint(goal,stack);
    }
    private static void hint(JsonObject goal,JsonArray stack){
        if(stack.isEmpty()){goal.remove("resumeHint");return;}
        var top=stack.get(stack.size()-1).getAsJsonObject();
        var hint=new JsonObject();
        hint.addProperty("root",first(stack.get(0).getAsJsonObject(),"milestones"));
        hint.addProperty("next",first(top,"milestones"));
        for(String k:List.of("method","exit","returnTo","priorRevision"))if(top.has(k))hint.add(k,top.get(k));
        goal.add("resumeHint",hint);
    }
    static void commit(JsonObject goal,JsonObject plan){
        var prior=goal.getAsJsonObject(FIELD);
        if(prior==null||!Objects.equals(prior.get("completed"),plan.get("completed")))resetWindow(goal);
        boolean achieved=prior!=null&&!Objects.equals(prior.get("completed"),plan.get("completed"));
        var stack=goal.getAsJsonArray("projectStack");
        if(plan.has("_revisionMode")){
            String mode=plan.remove("_revisionMode").getAsString();
            goal.addProperty("projectRevisionMode",goal.getAsJsonArray("updates").size()+"/"+mode);
            if(mode.equals("replace")){
                goal.remove("projectStack");goal.remove("resumeHint");stack=null;
                prior=null;
            }else if(stack!=null&&!stack.isEmpty()){
                var top=stack.get(stack.size()-1).getAsJsonObject();
                top.remove("priorRevision");
                top.remove("returnTo");
                hint(goal,stack);
            }
        }
        String next=first(plan,"milestones");
        int match=-1;
        if(stack!=null)for(int i=stack.size()-1;i>=0;i--)
            if(first(stack.get(i).getAsJsonObject(),"milestones").equals(next)){match=i;break;}
        if(match>=0){
            var saved=stack.remove(match).getAsJsonObject();
            if(!saved.has("priorRevision"))for(String key:List.of("checks","method","exit","returnTo","detour"))
                if(!plan.has(key)&&saved.has(key))plan.add(key,saved.get(key));
            hint(goal,stack);
        }else if(prior!=null&&!achieved&&plan.has("detour")&&!first(prior,"milestones").equals(next))suspend(goal,false);
        goal.add(FIELD,plan);
        if(achieved&&plan.has("ordered"))goal.remove("stageObjective");
        if(achieved&&plan.get("completed") instanceof JsonArray completed&&!completed.isEmpty()){
            var used=goal.getAsJsonArray("projectEvidence");
            if(used==null)goal.add("projectEvidence",used=new JsonArray());
            var job=completed.get(completed.size()-1).getAsJsonObject().get("job");
            if(job!=null&&!used.contains(job)){
                used.add(job.deepCopy());if(used.size()>128)used.remove(0);
                if(!goal.has(TaskPlan.FIELD)&&!goal.has("stageObjective")
                        &&GoalScheduler.metric(goal,"requests")>TaskPlan.value(goal,"lastRootRequest"))
                    GoalScheduler.advanceRoot(goal);
                else PlanningWatch.stageAdvanced(goal);
            }
        }
    }
    static void invalidate(JsonObject task){
        if(task.get("projectStack") instanceof JsonArray stack){
            for(var entry:stack)entry.getAsJsonObject().addProperty("priorRevision",true);
            hint(task,stack);
        }
        suspend(task,true);
        task.remove(FIELD);task.remove(BASE);task.remove("defeatProof");
        task.remove("stageObjective");
    }

    static JsonObject missing(JsonObject goal,net.minecraft.server.level.ServerPlayer actor){
        var result=new JsonObject();
        if(!(goal.get("stageObjective") instanceof JsonObject stage)||!stage.has("items"))return result;
        var held=Progress.inventory(actor);
        for(var entry:stage.getAsJsonObject("items").entrySet()){
            var id=entry.getKey();
            int actual=stage.has("produce")?Math.max(0,TaskPlan.value(goal.getAsJsonObject("produced"),id)
                    -TaskPlan.value(stage.getAsJsonObject("baseline"),id)):held.getOrDefault(id,0);
            int left=entry.getValue().getAsInt()-actual;
            if(left>0)result.addProperty(id,left);
        }
        return result;
    }
    static void checkOrder(JsonObject goal,JsonObject next,JsonObject stage,boolean done,net.minecraft.server.level.ServerPlayer actor){
        var old=goal.getAsJsonObject(FIELD);
        if(old==null||!old.has("ordered"))return;
        boolean advance=next!=null&&!Objects.equals(old.get("completed"),next.get("completed"));
        if(done&&old.getAsJsonArray("milestones").size()>1)throw new IllegalArgumentException("ORDERED_STAGES_REMAIN");
        if((advance||done)&&!missing(goal,actor).isEmpty())
            throw new IllegalArgumentException("ORDERED_STAGE_SHORT "+missing(goal,actor));
        if(!advance&&stage!=null&&goal.has("stageObjective")&&!stage.equals(goal.get("stageObjective")))
            throw new IllegalArgumentException("ORDERED_STAGE_PENDING 使用已有阶段条件，前置材料用工具参数");
    }

    // Stage stock and stage production are independent of final delivery and event proofs.
    static JsonObject stageTarget(JsonObject goal,JsonObject reply,boolean project,net.minecraft.server.level.ServerPlayer actor){
        String scope=reply.has("objectiveScope")?Tools.string(reply,"objectiveScope",12):"";
        reply.remove("objectiveScope");
        if(!Set.of("","stage","final").contains(scope))throw new IllegalArgumentException("EXPECTED_OBJECTIVE_SCOPE");
        if(!reply.has(TaskPlan.FIELD)||!(reply.has("tool")||reply.has("goals"))||scope.equals("final"))return null;
        if(!scope.equals("stage")&&!project)return null;
        var spec=SkillBook.object(reply,TaskPlan.FIELD);
        if(!scope.equals("stage")&&spec.equals(goal.get(TaskPlan.FIELD)))return null;
        if(!spec.has("items")||!Set.of("items","produce").containsAll(spec.keySet())
                ||goal.has("referencedProducts")||(!scope.equals("stage")&&TaskPlan.productionOrder(goal))){
            if(scope.equals("stage"))throw new IllegalArgumentException("STAGE_REQUIRES_STOCK_OR_PRODUCTION");
            return null;
        }
        var stage=TaskPlan.declaration(reply,new JsonObject(),actor);
        if(stage.has("produce")){
            var previous=goal.getAsJsonObject("stageObjective");
            var baseline=new JsonObject();
            var counts=goal.getAsJsonObject("produced");
            for(String id:stage.getAsJsonObject("items").keySet())
                baseline.addProperty(id,counts==null?0:TaskPlan.value(counts,id));
            if(previous!=null&&previous.has("baseline")&&stage.get("items").equals(previous.get("items")))
                baseline=previous.getAsJsonObject("baseline").deepCopy();
            stage.add("baseline",baseline);
        }
        reply.remove(TaskPlan.FIELD);
        return stage;
    }

    // Keep counters out of the transcript. Only publish a summary on an ordinary
    // planner call, never add a model turn, and do not promote notes to root progress.
    static void resetWindow(JsonObject goal){
        var base=new JsonObject();
        for(String name:COUNTERS)base.addProperty(name,GoalScheduler.metric(goal,name));
        goal.add(BASE,base);
    }
    static JsonObject review(JsonObject goal){
        if(goal.has("transfer")||goal.has("unreadUpdate"))return null;
        if(goal.has("planningWarning")){
            if(PlanningWatch.stalled(goal)%6!=0)return null;
            var reminder=new JsonObject();
            reminder.add("review",goal.get("planningWarning"));
            return reminder;
        }
        if(goal.has("action")||goal.has("uncertainWrite")||goal.has("lastError")||goal.has("replan"))return null;
        var base=goal.getAsJsonObject(BASE);
        if(!goal.has(FIELD)){
            // A model can ignore the optional project protocol. Still notice long
            // stretches of local success without any measured root progress.
            long since=Math.min(GoalScheduler.drift(goal),GoalScheduler.metric(goal,"requests")-
                    (base==null?0:base.get("requests").getAsLong()));
            if(!goal.has("autonomous")||!goal.get("autonomous").getAsBoolean()||since<24)return null;
            var reminder=new JsonObject();
            reminder.addProperty("requestsWithoutRootProgress",since);
            reminder.addProperty("review","请核实主线成果。长期任务可随下一步动作附 project 记录当前里程碑与未决条件。");
            return reminder;
        }
        if(base==null)return null;
        var delta=new JsonObject();
        for(String name:COUNTERS)delta.addProperty(name,Math.max(0,GoalScheduler.metric(goal,name)-base.get(name).getAsLong()));
        long turns=delta.get("requests").getAsLong();
        if(turns<8||turns<24&&delta.get("goalsMet").getAsLong()+delta.get("goalsBlocked").getAsLong()<3
                &&delta.get("deaths").getAsLong()<2)return null;
        delta.addProperty("review","本窗口未记录新里程碑。核对补给、往返和失败是否推进主线；可调整做法或保留原方案，直接附下一步。");
        return delta;
    }
    static String summary(JsonObject plan){
        String step=Warehouse.get(plan,"detour",first(plan,"checks"));
        return first(plan,"milestones")+(step.isEmpty()?"":" · "+step);
    }
    static void focus(JsonObject focus,JsonObject plan){
        // Replace one scalar in the JSON merge protocol. A cleared detour must
        // never linger in currentFocus after the full plan has been updated.
        String line=summary(plan);
        if(first(plan,"checks").isEmpty()&&!plan.has("detour")&&plan.has("exit"))
            line+=" · "+plan.get("exit").getAsString();
        focus.addProperty("project",line);
    }
}
