package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.server.level.ServerPlayer;

/** Invoked on the integrated server thread after the same ownership check as the command tree. */
record ControlService(Partner partner,RobotBody body,GoalLedger ledger,PortableStorage portable,
                      SkillBook skills,MachineRuntime machines,RouteBook routes,Tools tools,
                      String work,String transfer) {
    // Only copies cross from the integrated server to the settings screen.
    record Pack(List<ItemStack> main,List<ItemStack> equipment,List<ItemStack> box,List<ItemStack> ender,
                Set<Integer> cargo,int selected,int food,float health,String position) {}
    Pack pack(){
        if(body==null||!body.online())return null;
        var p=body.player();var inv=p.getInventory();
        var main=new ArrayList<ItemStack>(36);var cargo=new HashSet<Integer>();
        for(int i=0;i<36;i++){
            main.add(inv.getItem(i).copy());
            if(body.cargoSlot().test(i))cargo.add(i);
        }
        var worn=List.of(EquipmentSlot.HEAD,EquipmentSlot.CHEST,EquipmentSlot.LEGS,EquipmentSlot.FEET,EquipmentSlot.OFFHAND)
                .stream().map(k->p.getItemBySlot(k).copy()).toList();
        return new Pack(List.copyOf(main),worn,portable.displaySlots(p,PortableStorage.Pocket.SHULKER),
                portable.displaySlots(p,PortableStorage.Pocket.ENDER),Set.copyOf(cargo),inv.getSelectedSlot(),
                p.getFoodData().getFoodLevel(),p.getHealth(),p.blockPosition().toShortString());
    }
    void checkSlot(int slot,ItemStack expected){
        if(body==null||!body.online()||slot<0||slot>35||body.cargoSlot().test(slot)
                ||!ItemStack.matches(expected,body.player().getInventory().getItem(slot)))
            throw new IllegalArgumentException("槽位已变化或被任务占用，请刷新后重新选择");
    }
    private static JsonElement json(Object value){return AICraft.JSON.toJsonTree(value);}
    JsonObject snapshot(ServerPlayer owner,String section){
        var data=new JsonObject();
        boolean online=body!=null&&body.online();
        data.addProperty("online",online);
        data.addProperty("dimension",WorldAccess.dimension(owner.level()));
        data.addProperty("position",owner.blockPosition().toShortString().replace(",",""));
        data.addProperty("work",work);
        data.addProperty("state",ledger.state());
        data.addProperty("transfer",transfer);
        data.addProperty("current",ledger.goal==null?"":ledger.id());
        data.addProperty("portable",portable.enabled());
        data.addProperty("hasProject",partner.engineering.plan!=null);
        data.addProperty("project",partner.engineering.name);
        data.addProperty("projectState",partner.engineering.status);
        data.add("tasks",json(ledger.tasks()));data.addProperty("progress",ledger.progress());
        if(section.equals("model") && ledger.goal!=null && ledger.goal.has("metrics")){
            data.add("usage",ledger.goal.get("metrics").deepCopy());
            data.addProperty("cacheWarm",CacheUsage.warm(ledger.goal));
        }
        if((section.equals("home")||section.equals("tasks"))&&ledger.goal!=null)
            data.addProperty("currentStage",Warehouse.get(ledger.goal,"stage",""));
        if(section.equals("tasks")){
            if(ledger.goal!=null){
                var g=ledger.goal;
                if(ledger.state().equals("active")&&g.has("decisionCooldown"))data.addProperty("cooldownSeconds",Math.max(0,Math.ceilDiv(g.get("decisionCooldown").getAsLong()-owner.level().getServer().overworld().getGameTime(),20)));
                if(g.has("action")){
                    String pending=Warehouse.get(g.getAsJsonObject("action"),"tool","");
                    data.addProperty("pendingTool",pending);
                    String description=tools.descriptions().getOrDefault(pending,"正在核对操作");
                    data.addProperty("pendingLabel",description.split("[，。；]",2)[0]);
                }
                if(g.has("metrics"))data.add("taskMetrics",g.get("metrics").deepCopy());
                data.addProperty("nextOperations",g.has(TaskPlan.QUEUE)?g.getAsJsonArray(TaskPlan.QUEUE).size():0);
                if(g.has(TaskPlan.FIELD)&&online)data.add("remaining",TaskPlan.missing(g,body.player()));
            }
            var questions=new JsonObject();
            for(var target:ledger.replyTargets(owner.getUUID().toString()))
                if(!target.question().isBlank())questions.addProperty(target.id(),target.question());
            data.add("questions",questions);data.add("recent",json(ledger.recent));
        }
        data.add("machineNames",json(machines.suggestions()));
        data.add("checks",json(machines.checkpointSuggestions()));
        if(section.equals("home"))data.addProperty("skillCount",skills.describe().size());
        if(section.equals("skills")){
            data.add("catalog",skills.editorCatalog());
            data.add("stepTools",json(tools.descriptions()));
        }
        if(section.equals("machines")||section.equals("checks")){
            var rows=new JsonObject();machines.projectMachines().forEach(rows::add);
            data.add("machines",rows);
            data.add("rules",machines.checkpointEditor());
            data.add("readings",json(machines.checkpointCommand(owner,"list")));
        }
        if(section.equals("inventory"))data.add("inventory",partner.engineering.stock.report());
        if(section.equals("routes"))data.add("locations",json(routes.landmarks("",null)));
        if(section.equals("tools")||section.equals("skills"))data.add("tools",json(partner.toolSuggestions()));
        if(section.equals("body")){
            data.addProperty("nickname",RobotLook.current.name());
            data.addProperty("slim",RobotLook.current.slim());
            data.addProperty("skin",!RobotLook.current.png().isEmpty());
            var logistics=partner.engineering.logistics;
            data.add("gear",json(logistics.options));data.addProperty("coverage",logistics.coverage());data.addProperty("service",logistics.message);
            data.add("paths",json(logistics.zones().stream().filter(e->e.zone().role.equals("存入")&&e.zone().priority>0)
                    .map(e->e.zone().priority+" · "+e.id()+" / "+e.zone().name+" · "+e.zone().accept).toList()));
        }
        if(online&&section.equals("body")){
            data.add("storage",json(portable.status(body.player(),false)));
        }
        return data;
    }
    JsonElement act(ServerPlayer owner,String action,JsonObject args){
        String id=args.has("id")?args.get("id").getAsString():"";
        String text=args.has("text")?args.get("text").getAsString().strip():"";
        switch(action){
            case "read" -> {}
            case "appearance" -> RobotLook.save(owner.level().getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("aicraft"),args);
            case "spawn" -> partner.spawn(owner);
            case "dismiss" -> partner.dismiss(owner);
            case "stop" -> {
                if(!id.isEmpty()&&(ledger.goal==null||ledger.finished()||!id.equals(ledger.id())))
                    throw new IllegalArgumentException("当前任务已切换，请刷新后再暂停。");
                partner.stop(owner);
            }
            case "resume" -> partner.resume(owner,id.isEmpty()?null:id);
            case "new" -> partner.newGoal(owner,Tools.string(args,"text",4000));
            case "queue","urgent" -> partner.enqueue(owner,Tools.string(args,"text",4000),action.equals("urgent"));
            case "reply" -> partner.replyTask(owner,id,Tools.string(args,"text",4000));
            case "promote" -> partner.promoteTask(id);
            case "removeTask" -> partner.removeTask(id);
            case "amount" -> partner.transferAmount(owner,Tools.integer(args.get("amount"),"amount",1,TransferWork.MAX_AMOUNT));
            case "destination" -> {
                var level=MachineFiles.level(owner.level().getServer(),Tools.string(args,"dimension",96));
                if(level==null)throw new IllegalArgumentException("目标维度不存在");
                partner.transferDestination(owner,Tools.position(args,"pos"),level);
            }
            case "learn" -> partner.learn(owner);
            case "teach" -> partner.teach(owner,Tools.string(args,"text",3900));
            case "terms" -> partner.terms(owner,text);
            case "portable" -> partner.portableEnabled(owner,Tools.bool(args,"enabled"));
            case "bind" -> partner.portableBind(owner,PortableStorage.Pocket.parse(id),Tools.integer(args.get("slot"),"slot",0,35));
            case "release" -> partner.portableRelease(owner,PortableStorage.Pocket.parse(id));
            case "skillCheck" -> {
                var checked=skills.validateDefinition(args);
                checked.addProperty("校验","参数、工具字段和引用通过检查，尚未运行或保存");
                return checked;
            }
            case "skillEdit" -> skills.edit(args);
            case "activate" -> skills.activate(args);
            case "reload" -> {
                var result=json(skills.reload().evidence()).getAsJsonObject();
                return result.get("errors");
            }
            case "platformPreview" -> {
                var m=machines.projectMachines().get(id);
                var w=MachineFiles.level(owner.level().getServer(),m.get("dimension").getAsString());
                if(w!=owner.level())throw new IllegalArgumentException("请先进入机器所在维度");
                var feet=MachineAccess.scan(w,Warehouse.pos(Tools.string(args,"seed",96)),Integer.parseInt(Tools.string(args,"radius",3)));
                var out=new JsonArray();out.add("可站立 "+feet.size()+" 格");
                feet.stream().map(net.minecraft.core.BlockPos::of).sorted().limit(100).forEach(p->out.add(Warehouse.xyz(p)));
                return out;
            }
            case "stationPreview" -> {
                var m=machines.projectMachines().get(id);
                var w=MachineFiles.level(owner.level().getServer(),m.get("dimension").getAsString());
                return json(AssemblyStation.job(w,Tools.string(args,"recipe",128),Tools.integer(args.get("amount"),"amount",1,65536),
                        args.has("inputs")?Arrays.asList(AICraft.JSON.fromJson(args.get("inputs"),String[].class)):List.of()));
            }
            case "gear" -> {
                if(!work.isBlank())throw new IllegalArgumentException("请待当前作业结束再修改随身物资");
                partner.engineering.logistics.configure(AICraft.JSON.fromJson(args,RobotSupplies.Options.class),true);
            }
            case "rescan" -> partner.engineering.stock.rebuild=true;
            case "machineEdit" -> {machines.editMachine(owner,args);partner.engineering.stock.rebuild=true;}
            case "checkEdit" -> machines.editCheckpoint(args);
            case "pin","unpin","removeCheck" -> machines.checkpointCommand(owner,
                    (action.equals("removeCheck")?"remove":action)+" "+MachineFiles.id(id));
            case "start","stopMachine","removeMachine","stock","show","alert","ask" -> {
                var what=switch(action){case "removeMachine"->"remove";case "stopMachine"->"stop";default->action;};
                if(action.equals("removeMachine")){
                    if(!args.has("revision")||machines.revision(id)!=args.get("revision").getAsInt())
                        throw new IllegalStateException("机器档案已变化，请刷新后重新确认");
                    partner.engineering.stock.rebuild=true;
                }
                var result=machines.command(owner,what+" "+MachineFiles.id(id)+(text.isEmpty()?"":" "+text));
                if(action.equals("show")||action.equals("stock")||action.equals("ask"))return json(result);
            }
            case "describe" -> {
                var entry=tools.describe(id);
                return json(entry!=null?entry:partner.toolSuggestions().getOrDefault(id,id));
            }
            case "run" -> partner.direct(owner,id,SkillBook.object(args,"args"));
            default -> throw new IllegalArgumentException("不支持的操作");
        }
        return JsonNull.INSTANCE;
    }
}
