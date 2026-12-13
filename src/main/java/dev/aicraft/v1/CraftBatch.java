package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Inventory targets, not production deltas. Reissuing a batch plans only the current deficits. */
final class CraftBatch implements Work {
    private static final String TABLE="minecraft:crafting_table";
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final Map<String,Integer> targets=new LinkedHashMap<>();
    private final Deque<BatchRecipes.Step> steps=new ArrayDeque<>();
    private final String family;
    private BatchRecipes.Step fixed;
    private int reservedTables;

    // Project jobs already chose a validated recipe. Do not recursively re-plan using other finished goods.
    CraftBatch(RobotBody body,BatchRecipes.Step step,int keepTables){
        this.body=body;actor=body.player();world=actor.level();family="";
        table=nearbyTable();fixed=step;reservedTables=keepTables;
        targets.put(step.output(),stock().getOrDefault(step.output(),0)+step.count());
    }
    private BlockPos table, pad;
    private boolean placeTable, started, changed;
    private String axe, missing;
    private int completed, stripped, before, ticks;
    private enum Phase { TABLE, GRID, PLACE, STRIP, BREAK, PICKUP }
    private Phase phase;
    private Work current;

    CraftBatch(RobotBody body,JsonObject args) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        boolean group=args.has("family");
        if (args.has("targets")==group || args.has("output") || args.has("recipe") || args.has("components")
                || args.has("pickup") || args.has("idleTicks") || !group && args.has("amount")
                || args.has("delivery") && !"inventory".equals(Tools.string(args,"delivery",16)))
            throw new IllegalArgumentException("BATCH_EXPECTS_TARGETS_OR_FAMILY_INVENTORY_ONLY");
        if (group) {
            family=Tools.string(args,"family",48).replaceFirst("^minecraft:","");
            if (!family.matches("[a-z_]+") || !(exists(family+"_log") || exists(family+"_stem")))
                throw new IllegalArgumentException("EXPECTED_WOOD_FAMILY e.g. oak");
            int n=Tools.integer(args.get("amount"),"amount",1,64);
            String raw=exists(family+"_log")?"log":"stem";
            String bark=raw.equals("log")?"wood":"hyphae";
            // Reserve raw products before converting any interchangeable log into planks.
            for (String name:List.of(family+"_"+bark,"stripped_"+family+"_"+raw,"stripped_"+family+"_"+bark))
                if (exists(name)) targets.put("minecraft:"+name,n);
            for (String suffix:List.of("shelf","planks","stairs","slab","fence","fence_gate","door","trapdoor",
                    "pressure_plate","button","sign","boat","chest_boat")) {
                String name=family+"_"+suffix;
                if (exists(name)) targets.put("minecraft:"+name,n);
            }
        } else {
            family="";
            var requested=SkillBook.object(args,"targets");
            if (requested.isEmpty() || requested.size()>32) throw new IllegalArgumentException("EXPECTED_1_TO_32_TARGETS");
            for (var entry:requested.entrySet()) {
                var id=Identifier.tryParse(entry.getKey());
                if (id==null || !BuiltInRegistries.ITEM.containsKey(id) || id.toString().equals("minecraft:air")
                        || targets.containsKey(id.toString())) throw new IllegalArgumentException("INVALID_OR_DUPLICATE_TARGET "+entry.getKey());
                targets.put(id.toString(),Tools.integer(entry.getValue(),"target",1,256));
            }
        }
        table=args.has("pos")?Tools.position(args,"pos"):nearbyTable();
    }

    private static boolean exists(String name) { return BuiltInRegistries.ITEM.containsKey(Identifier.parse("minecraft:"+name)); }

    static boolean usable(ItemStack stack) {
        return !stack.isEmpty() && !PortableStorage.reserved(stack)
                && ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance());
    }

    private Map<String,Integer> stock() {
        var result=new HashMap<String,Integer>();
        for (var stack:actor.getInventory().getNonEquipmentItems())
            if (usable(stack)) result.merge(WorldAccess.item(stack),stack.getCount(),Integer::sum);
        return result;
    }

    private BlockPos nearbyTable() {
        var feet=actor.blockPosition();
        BlockPos found=null;
        for (var pos:BlockPos.betweenClosed(feet.offset(-5,-2,-5),feet.offset(5,2,5))) {
            var state=WorldAccess.state(world,pos);
            if (state!=null && state.is(Blocks.CRAFTING_TABLE) && (found==null || feet.distSqr(pos)<feet.distSqr(found)))
                found=pos.immutable();
        }
        return found;
    }

    private BlockPos emptyPad() {
        var feet=actor.blockPosition();
        for (var d:Direction.Plane.HORIZONTAL) {
            var p=feet.relative(d);
            var floor=WorldAccess.state(world,p.below());
            var state=WorldAccess.state(world,p);
            if (!p.equals(table) && state!=null && state.isAir() && SafeExcavation.dry(floor)
                    && floor.isFaceSturdy(world,p.below(),Direction.UP) && !floor.hasBlockEntity()
                    && world.mayInteract(actor,p) && world.getWorldBorder().isWithinBounds(p)
                    && WorldAccess.contact(actor,actor.getEyePosition(),p.below(),Direction.UP)!=null) return p;
        }
        return null;
    }

    private Receipt prepare() {
        started=true;
        var initial=stock();
        if (deficits(initial).isEmpty()) return Receipt.verified(progress());
        if(fixed!=null){
            if(fixed.table()&&table==null){
                if(initial.getOrDefault(TABLE,0)<=reservedTables+Collections.frequency(fixed.inputs(),TABLE)*fixed.runs())
                    return stop("CRAFTING_TABLE_REQUIRED");
                initial.merge(TABLE,-1,Integer::sum);
                table=emptyPad();
                if(table==null)return stop("NO_SAFE_TABLE_SPACE");
                placeTable=true;
            }
            if(!fitsPlan(initial,List.of(fixed)))return stop("BATCH_NEEDS_INVENTORY_SPACE");
            steps.add(fixed);
            return null;
        }
        var planner=new BatchRecipes(actor);
        var plan=planner.plan(initial,targets);
        if (planner.missing()!=null) { missing=planner.missing(); return stop("BATCH_PLAN_INCOMPLETE"); }
        if (plan.stream().anyMatch(BatchRecipes.Step::table)) {
            if (table==null) {
                if (initial.getOrDefault(TABLE,0)<1) return stop("CRAFTING_TABLE_REQUIRED");
                initial.merge(TABLE,-1,Integer::sum);
                plan=planner.plan(initial,targets);
                if (planner.missing()!=null) { missing=planner.missing(); return stop("BATCH_PLAN_INCOMPLETE"); }
                table=emptyPad();
                if (table==null) return stop("NO_SAFE_TABLE_SPACE");
                placeTable=true;
            } else {
                var state=WorldAccess.state(world,table);
                if (state==null || !state.is(Blocks.CRAFTING_TABLE)) return stop("TABLE_UNAVAILABLE");
            }
        }
        int logs=plan.stream().filter(BatchRecipes.Step::strip).mapToInt(BatchRecipes.Step::count).sum();
        if (plan.stream().mapToLong(BatchRecipes.Step::runs).sum()>4096) return stop("BATCH_SEARCH_LIMIT");
        if (logs>0) {
            for (var stack:actor.getInventory().getNonEquipmentItems()) {
                if (stack.is(ItemTags.AXES) && !PortableStorage.reserved(stack)
                        && stack.getMaxDamage()-stack.getDamageValue()>logs*2) { axe=WorldAccess.item(stack); break; }
            }
            if (axe==null) return stop("BATCH_NEEDS_AXE");
            pad=emptyPad();
            if (pad==null) return stop("NO_SAFE_STRIPPING_SPACE");
        }
        int required=targets.entrySet().stream().mapToInt(e->Math.ceilDiv(e.getValue(),
                BuiltInRegistries.ITEM.getValue(Identifier.parse(e.getKey())).getDefaultInstance().getMaxStackSize())).sum();
        if (required>36) return stop("BATCH_TARGETS_EXCEED_INVENTORY");
        if (!fitsPlan(initial,plan)) return stop("BATCH_NEEDS_INVENTORY_SPACE");
        steps.addAll(plan);
        return null;
    }

    // Include tools, protected items, intermediate stacks and non-stackable outputs.
    // The live menu still checks exact stacks and container remainders on every craft.
    private boolean fitsPlan(Map<String,Integer> initial,List<BatchRecipes.Step> plan) {
        int capacity=36;
        for (var s:actor.getInventory().getNonEquipmentItems())
            if (!s.isEmpty() && !usable(s)) capacity--;
        var counts=new HashMap<>(initial);
        var sizes=new HashMap<String,Integer>();
        for (var step:plan) {
            for (int i=0;i<step.runs();i++) {
                for (String id:step.inputs()) if (counts.merge(id,-1,Integer::sum)<0) return false;
                counts.merge(step.output(),step.count()/step.runs(),Integer::sum);
                int slots=0;
                for (var e:counts.entrySet()) {
                    int size=sizes.computeIfAbsent(e.getKey(),key->
                            BuiltInRegistries.ITEM.getValue(Identifier.parse(key)).getDefaultInstance().getMaxStackSize());
                    slots+=Math.ceilDiv(e.getValue(),size);
                }
                if (slots>capacity) return false;
            }
        }
        return true;
    }

    @Override public Receipt tick() {
        if (!body.online() || actor!=body.player() || actor.level()!=world) return stop("BODY_CHANGED");
        if (++ticks>24000) return stop("BATCH_TIME_LIMIT");
        if (!started) return prepare();
        if (current!=null) {
            if (phase==Phase.PICKUP && stock().getOrDefault(steps.getFirst().output(),0)>before) {
                current.cancel();
                current=null;
                return collected(steps.getFirst());
            }
            var result=current.tick();
            if (result==null) return null;
            var finished=current;
            current.cancel();
            current=null;
            if (!result.state().equals("verified")) {
                changed|=result.state().equals("partial");
                return stop(result.code());
            }
            changed=true;
            if (phase==Phase.TABLE) { placeTable=false; return null; }
            var step=steps.getFirst();
            switch (phase) {
                case GRID -> {
                    if (stock().getOrDefault(step.output(),0)<before+step.count()) return stop("BATCH_OUTPUT_NOT_IN_PACK");
                    steps.removeFirst();
                    completed++;
                }
                case PLACE -> {
                    int slot=HandInventory.find(actor,s->false,stack->axe.equals(WorldAccess.item(stack)) && !PortableStorage.reserved(stack));
                    if (slot<0 || HandInventory.hold(actor,slot)<0) return stop("BATCH_NEEDS_AXE");
                    phase=Phase.STRIP;
                    current=new BlockWork(body,pad,BlockWork.Operation.USE,null,step.inputs().getFirst(),axe);
                }
                case STRIP -> {
                    phase=Phase.BREAK;
                    current=new BreakWork(body,List.of(pad),axe,step.output(),HandInventory.Mining.AUTO).trackDrops();
                }
                case BREAK -> {
                    if (stock().getOrDefault(step.output(),0)>before) return collected(step);
                    var drops=((BreakWork)finished).matchingDrops(step.output());
                    if (drops.isEmpty()) return stop("BATCH_DROP_UNOBSERVED");
                    var args=new JsonObject();
                    args.addProperty("item",step.output());
                    args.addProperty("radius",4);
                    phase=Phase.PICKUP;
                    current=new GroundCollection(body,args,Vec3.atCenterOf(pad)).limitOpening(0).onlyDrops(drops);
                }
                case PICKUP -> { return collected(step); }
                default -> throw new IllegalStateException("BATCH_PHASE");
            }
            return null;
        }
        if (placeTable) {
            phase=Phase.TABLE;
            current=place(table,TABLE);
        } else if (steps.isEmpty()) {
            return deficits(stock()).isEmpty()?Receipt.verified(progress()):stop("BATCH_INVENTORY_CHANGED");
        } else {
            var step=steps.getFirst();
            before=stock().getOrDefault(step.output(),0);
            if (step.strip()) {
                pad=emptyPad();
                if (pad==null) return stop("NO_SAFE_STRIPPING_SPACE");
                phase=Phase.PLACE;
                current=place(pad,step.inputs().getFirst());
            } else {
                var args=new JsonObject();
                args.addProperty("output",step.output());
                args.addProperty("recipe",step.recipe());
                args.addProperty("amount",step.count());
                if (step.table()) args.add("pos",AICraft.JSON.toJsonTree(WorldAccess.coords(table)));
                phase=Phase.GRID;
                current=new CraftWork(body,args).exactInputs(step.inputs());
            }
        }
        return null;
    }

    private Receipt collected(BatchRecipes.Step step) {
        if (stock().getOrDefault(step.output(),0)<=before) return stop("BATCH_PICKUP_UNCONFIRMED");
        if (++stripped>=step.count()) { steps.removeFirst(); completed++; stripped=0; }
        return null;
    }

    private BlockWork place(BlockPos p,String item) {
        return new BlockWork(body,p,BlockWork.Operation.PLACE,Direction.UP,"minecraft:air",item);
    }

    private Map<String,Integer> deficits(Map<String,Integer> now) {
        var result=new LinkedHashMap<String,Integer>();
        targets.forEach((id,n)->{ int gap=n-now.getOrDefault(id,0); if (gap>0) result.put(id,gap); });
        return result;
    }

    private Receipt stop(String code) {
        return changed?Receipt.partial(code,progress()):Receipt.blocked(code,progress());
    }

    @Override public List<List<Integer>> recoveryTargets() {
        var out=new ArrayList<List<Integer>>();
        if (table!=null) out.add(WorldAccess.coords(table));
        if (pad!=null) out.add(WorldAccess.coords(pad));
        return out;
    }
    @Override public Object progress() {
        var now=stock();
        var counts=new LinkedHashMap<String,Integer>();
        targets.keySet().forEach(id->counts.put(id,now.getOrDefault(id,0)));
        var result=new LinkedHashMap<String,Object>();
        result.put("batchCounts",counts);
        result.put("deficits",deficits(now));
        result.put("completedSteps",completed);
        result.put("remainingSteps",steps.size());
        if (!steps.isEmpty()) result.put("output",steps.getFirst().output());
        if (!family.isEmpty()) result.put("family",family);
        if (missing!=null) result.put("missingMaterials",missing);
        if (phase!=null) result.put("phase",phase.name());
        if (table!=null) result.put("workstation",WorldAccess.coords(table));
        if (pad!=null) result.put("stripAt",WorldAccess.coords(pad));
        return result;
    }
    @Override public void cancel() { if (current!=null) current.cancel(); }
}
