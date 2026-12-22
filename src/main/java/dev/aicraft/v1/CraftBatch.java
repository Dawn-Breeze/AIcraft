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
    private BatchRecipes.Step fixed;
    private int reservedTables;

    // Project jobs already chose a validated recipe. Do not recursively re-plan using other finished goods.
    CraftBatch(RobotBody body,BatchRecipes.Step step,int keepTables){
        this.body=body;actor=body.player();world=actor.level();
        table=nearbyTable(actor);fixed=step;reservedTables=keepTables;
        targets.put(step.output(),held().getOrDefault(step.output(),0)+step.count());
    }
    private BlockPos table, pad;
    private boolean placeTable, started, changed;
    private String axe, missing;
    private Map<String,Integer> initialCounts,shortages=Map.of();
    private int completed, stripped, before, ticks;
    private enum Phase { MAKE_TABLE, TABLE, GRID, PLACE, STRIP, BREAK, PICKUP }
    private Phase phase;
    private Work current;

    CraftBatch(RobotBody body,JsonObject args) {
        this.body=body;
        actor=body.player();
        world=actor.level();
        if (!args.has("targets") || args.has("output") || args.has("recipe") || args.has("components")
                || args.has("pickup") || args.has("idleTicks") || args.has("amount")
                || args.has("delivery") && !"inventory".equals(Tools.string(args,"delivery",16)))
            throw new IllegalArgumentException("BATCH_EXPECTS_TARGETS_INVENTORY_ONLY");
        targets.putAll(requested(args));
        table=args.has("pos")?Tools.position(args,"pos"):nearbyTable(actor);
    }
    static Map<String,Integer> requested(JsonObject args) {
            var targets=new LinkedHashMap<String,Integer>();
            var requested=SkillBook.object(args,"targets");
            if (requested.isEmpty() || requested.size()>32) throw new IllegalArgumentException("EXPECTED_1_TO_32_TARGETS");
            for (var entry:requested.entrySet()) {
                var id=Identifier.tryParse(entry.getKey());
                if (id==null || !BuiltInRegistries.ITEM.containsKey(id) || id.toString().equals("minecraft:air")
                        || targets.containsKey(id.toString())) throw new IllegalArgumentException("INVALID_OR_DUPLICATE_TARGET "+entry.getKey());
                targets.put(id.toString(),Tools.integer(entry.getValue(),"target",1,256));
            }
            return targets;
    }

    static boolean usable(ItemStack stack) {
        return !stack.isEmpty() && !PortableStorage.reserved(stack)
                && ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance());
    }

    private final Map<String,Integer> produced=new LinkedHashMap<>();
    private final List<Object> children=new ArrayList<>();
    // Only the pack supplies the live crafting grid. Bound shulkers also satisfy final holdings.
    static Map<String,Integer> stock(RobotBody body,boolean portable){
        var actor=body.player();
        var result=new HashMap<String,Integer>();
        var inv=actor.getInventory();
        for(int i=0;i<36;i++){
            var s=inv.getItem(i);
            if(!body.cargoSlot().test(i)&&usable(s))result.merge(WorldAccess.item(s),s.getCount(),Integer::sum);
        }
        var ext=PortableStorage.of(inv);
        if(portable&&ext!=null)ext.addCarried(actor,result,CraftBatch::usable);
        return result;
    }
    private Map<String,Integer> stock(){return stock(body,false);}
    private boolean packOnly;
    private Map<String,Integer> held(){return stock(body,!packOnly);}

    static BlockPos nearbyTable(ServerPlayer actor) {
        var world=actor.level();
        var feet=actor.blockPosition();
        BlockPos found=null;
        for (var pos:BlockPos.betweenClosed(feet.offset(-5,-2,-5),feet.offset(5,2,5))) {
            var state=WorldAccess.state(world,pos);
            if (state!=null && state.is(Blocks.CRAFTING_TABLE) && !MachineAccess.protectedAt(world,pos) && (found==null || feet.distSqr(pos)<feet.distSqr(found)))
                found=pos.immutable();
        }
        return found;
    }

    private BlockPos emptyPad() {
        var feet=actor.blockPosition();
        for (var cursor:BlockPos.withinManhattan(feet,4)) {
            var p=cursor.immutable();
            if (Math.abs(p.getY()-feet.getY())>1 || p.getX()==feet.getX() && p.getZ()==feet.getZ() || !world.noCollision(new net.minecraft.world.phys.AABB(p))) continue;
            var floor=WorldAccess.state(world,p.below());
            var state=WorldAccess.state(world,p);
            if (!p.equals(table) && WorldGuard.risk(world,p).isEmpty() && state!=null && state.isAir() && SafeExcavation.dry(floor)
                    && floor.isFaceSturdy(world,p.below(),Direction.UP) && !floor.hasBlockEntity()
                    && world.mayInteract(actor,p) && world.getWorldBorder().isWithinBounds(p)
                    && WorldAccess.contact(actor,actor.getEyePosition(),p.below(),Direction.UP)!=null) return p;
        }
        return null;
    }

    private Receipt prepare() {
        started=true;
        var initial=stock();
        var carried=held();
        if(initialCounts==null)initialCounts=Map.copyOf(carried);
        if (deficits(carried).isEmpty()) return Receipt.verified(progress());
        var packTargets=new LinkedHashMap<String,Integer>();
        targets.forEach((id,n)->{
            int inBox=carried.getOrDefault(id,0)-initial.getOrDefault(id,0);
            if(n>inBox)packTargets.put(id,n-inBox);
        });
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
        var plan=planner.plan(initial,packTargets);
        if (planner.missing()!=null) { missing=planner.missing(); shortages=planner.shortages; return stop("BATCH_PLAN_INCOMPLETE"); }
        if (plan.stream().anyMatch(BatchRecipes.Step::table)) {
            if (table==null) {
                if (initial.getOrDefault(TABLE,0)<1) {
                    // Prove that one extra table and all final targets fit before spending any materials.
                    if (emptyPad()==null) return stop("NO_SAFE_TABLE_SPACE");
                    var all=new LinkedHashMap<String,Integer>();
                    all.put(TABLE,1);
                    packTargets.forEach((k,n)->all.merge(k,n,Integer::sum));
                    var combined=planner.plan(initial,all);
                    if (planner.missing()!=null || !fitsPlan(initial,combined)) return stop("CRAFTING_TABLE_REQUIRED");
                    var prefix=planner.plan(initial,Map.of(TABLE,1));
                    if (prefix.isEmpty() || prefix.stream().anyMatch(s->s.table()||s.strip())) return stop("CRAFTING_TABLE_REQUIRED");
                    var args=new JsonObject();
                    args.add("targets",AICraft.JSON.toJsonTree(Map.of(TABLE,1)));
                    phase=Phase.MAKE_TABLE;
                    // This table must be ready for placement, not stored in a pocket.
                    var tableBatch=new CraftBatch(body,args);
                    tableBatch.packOnly=true;
                    current=tableBatch;
                    return null;
                }
                initial.merge(TABLE,-1,Integer::sum);
                plan=planner.plan(initial,packTargets);
                if (planner.missing()!=null) { missing=planner.missing(); shortages=planner.shortages; return stop("BATCH_PLAN_INCOMPLETE"); }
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
        int required=packTargets.entrySet().stream().mapToInt(e->Math.ceilDiv(e.getValue(),
                BuiltInRegistries.ITEM.getValue(Identifier.parse(e.getKey())).getDefaultInstance().getMaxStackSize())).sum();
        if (required>36&&PortableStorage.of(actor.getInventory())==null) return stop("BATCH_TARGETS_EXCEED_INVENTORY");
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
        var storage=PortableStorage.of(actor.getInventory());
        var overflow=new ArrayList<ItemStack>();
        for(var bag:PortableStorage.bags(actor))if("shulker".equals(PortableStorage.scope(bag)))
            for(int i=0;i<bag.getContainerSize();i++)overflow.add(bag.getItem(i).copy());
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
                // Never plan a pocket stack as input for a later step.
                if (slots>capacity) {
                    var output=step.output();
                    if(packOnly||storage==null||!targets.containsKey(output)||plan.stream().anyMatch(later->later.inputs().contains(output)))return false;
                    int n=step.count()/step.runs();
                    var stack=BuiltInRegistries.ITEM.getValue(Identifier.parse(output)).getDefaultInstance();
                    if(!storage.fits(actor,stack,n)||ProjectManifest.reserve(overflow,stack,n)<n)return false;
                    counts.merge(output,-n,Integer::sum);
                }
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
            if(finished instanceof CraftWork craft&&craft.crafted()>0){
                produced.merge(steps.getFirst().output(),craft.crafted(),Integer::sum);
                changed=true;
            }
            if(phase==Phase.GRID||phase==Phase.MAKE_TABLE||!result.state().equals("verified"))
                children.add(Map.of("phase",phase.name(),"receipt",result));
            current.cancel();
            current=null;
            if (!result.state().equals("verified")) {
                changed|=result.state().equals("partial");
                return stop(result.code());
            }
            changed=true;
            if (phase==Phase.MAKE_TABLE) {
                if (stock().getOrDefault(TABLE,0)<1) return stop("TABLE_NOT_IN_PACK");
                started=false;
                return null;
            }
            if (phase==Phase.TABLE) { FacilityManager.deployed(body,table); placeTable=false; return null; }
            var step=steps.getFirst();
            switch (phase) {
                case GRID -> {
                    var grid=(CraftWork)finished;
                    if(grid.crafted()<step.count()||grid.stored()!=grid.crafted())return stop("EFFECT_UNCONFIRMED");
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
            return deficits(held()).isEmpty()?Receipt.verified(progress()):stop("BATCH_INVENTORY_CHANGED");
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
        var now=held();
        var counts=new LinkedHashMap<String,Integer>();
        targets.keySet().forEach(id->counts.put(id,now.getOrDefault(id,0)));
        var result=new LinkedHashMap<String,Object>();
        result.put("batchCounts",counts);
        var gained=new LinkedHashMap<String,Integer>();
        counts.forEach((id,n)->gained.put(id,initialCounts!=null?n-initialCounts.getOrDefault(id,0):0));
        result.put("netChange",gained);
        result.put("produced",Map.copyOf(produced));
        result.put("operations",List.copyOf(children));
        if(!shortages.isEmpty())result.put("shortages",shortages);
        result.put("deficits",deficits(now));
        result.put("completedSteps",completed);
        result.put("remainingSteps",steps.size());
        if (!steps.isEmpty()) result.put("output",steps.getFirst().output());
        if (missing!=null) result.put("missingMaterials",missing);
        if (phase!=null) result.put("phase",phase.name());
        if (table!=null) result.put("workstation",WorldAccess.coords(table));
        if (pad!=null) result.put("stripAt",WorldAccess.coords(pad));
        return result;
    }
    @Override public void cancel() { if (current!=null) current.cancel(); }
}
