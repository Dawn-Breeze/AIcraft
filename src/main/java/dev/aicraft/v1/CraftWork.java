package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Prediction;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.block.Blocks;

/** One vanilla result-slot pickup per craft. Only its cursor stack is eligible for ejection. */
public final class CraftWork implements Work {
    private static final Map<Player,CraftWork> collectors=new WeakHashMap<>();
    private final RobotBody body;
    private final ServerPlayer actor;
    private final ServerLevel world;
    private final BlockPos table;
    private Navigation walk;
    private final String output, recipeId, delivery;
    private final JsonObject components;
    private final int amount, waitLimit;
    private final boolean pickup;
    private Choice choice;
    private boolean station;
    private int stationIdle;
    CraftWork station(List<String> inputs){station=true;return exactInputs(inputs);}
    int ejected(){return dropped;}
    int idle(){return stationIdle;}
    private List<String> exactInputs;
    CraftWork exactInputs(List<String> items) { exactInputs=List.copyOf(items); return this; }
    private AbstractCraftingMenu menu;
    private ItemEntity accepting;
    private int waiting, crafted, kept, dropped, pickedUp, inPack, inPocket;
    private final Map<Integer,Integer> inputSlots=new LinkedHashMap<>();
    int stored(){return kept;}
    int crafted(){return crafted;}
    private Map<String,Integer> locations(ItemStack outputStack){
        var slots=new LinkedHashMap<String,Integer>();
        for(var bag:PortableStorage.bags(actor))for(int i=0;i<ProjectStock.limit(bag);i++){
            var s=bag.getItem(i);
            if(ItemStack.isSameItemSameComponents(outputStack,s))slots.put(PortableStorage.scope(bag)+"/"+i,s.getCount());
        }
        return slots;
    }
    private boolean ownsMenu;
    private boolean ownsGrid;

    private record Choice(RecipeHolder<?> holder,CraftingRecipe recipe,ItemStack display,int available) {}

    static void register(Tools tools) {
        String options="pos recipe components pickup";
        tools.register("craft.plan","按当前存档工作台配方查询。output 为物品 ID，amount 为要生产的件数。pos 是工作台坐标，省略使用随身 2x2；pickup=true 把脚边掉落物样本计入材料估算。","output amount",options,
                (body,args) -> Work.immediate(() -> new CraftWork(body,args).plan()));
        tools.register("craft.execute","单件传 output,amount,delivery 或批量传 targets={物品ID:最终数量}。批量只入背包，可指定工作台 pos，按需在身边放置工作台和原木去皮。单件使用原版网格配方生产至少 amount 件 output。delivery=inventory 入包或 drop 向前抛出新产物。需要工作台请传 pos。pickup=true 按需拾取脚边原料，idleTicks 指定断料时等补给的上限。返回实际合成、入包与抛出数量。","",options+" output amount delivery targets idleTicks",(body,args) -> {
                    if (args.has("targets")) return new CraftBatch(body,args);
                    for (String key:List.of("output","amount","delivery"))
                        if (!args.has(key)) throw new IllegalArgumentException("MISSING "+key);
                    return new CraftWork(body,args);
                });
    }

    CraftWork(RobotBody body,JsonObject args) {
        this.body=body; actor=body.player(); world=actor.level();
        output=Tools.optionalId(args,"output"); recipeId=Tools.optionalId(args,"recipe");
        amount=Tools.integer(args.get("amount"),"amount",1,65536);
        delivery=args.has("delivery") ? Tools.string(args,"delivery",16) : "inventory";
        if (!Set.of("inventory","drop").contains(delivery)) throw new IllegalArgumentException("DELIVERY_EXPECTED_INVENTORY_OR_DROP");
        pickup=args.has("pickup") && Tools.bool(args,"pickup");
        waitLimit=args.has("idleTicks") ? Tools.integer(args.get("idleTicks"),"idleTicks",0,12000) : pickup ? 60 : 0;
        components=Tools.components(args);
        table=args.has("pos") ? Tools.position(args,"pos") : null;
    }

    private List<ItemEntity> ground(java.util.function.Predicate<ItemEntity> filter,int max) {
        var result=new ArrayList<ItemEntity>();
        world.getEntities(EntityTypeTest.forClass(ItemEntity.class),actor.getBoundingBox().inflate(1,.5,1),e->!Discard.marked(e)&&filter.test(e),result,max);
        return result;
    }
    private Choice select(int width) {
        var inventory=new StackedItemContents();
        actor.getInventory().fillStackedContents(inventory);
        if (pickup) for (var entity:ground(e->!e.hasPickUpDelay(),64)) inventory.accountSimpleStack(entity.getItem());
        var ctx=SlotDisplayContext.fromLevel(world);
        Choice best=null;
        for (var holder:world.recipeAccess().getRecipes()) {
            if (!(holder.value() instanceof CraftingRecipe r) || r.placementInfo().isImpossibleToPlace()) continue;
            String id=holder.id().identifier().toString();
            if (recipeId!=null && !recipeId.equals(id)) continue;
            if (r instanceof ShapedRecipe shaped && (shaped.getWidth()>width || shaped.getHeight()>width)
                    || r.placementInfo().ingredients().size()>width*width) continue;
            for (var entry:r.display()) {
                var stack=entry.result().resolveForFirstStack(ctx);
                if (stack.isEmpty() || !output.equals(WorldAccess.item(stack)) || !ItemFacts.matches(world,stack,components)) continue;
                int available=inventory.getBiggestCraftableStack(r,Math.ceilDiv(amount,stack.getCount()),null);
                if (best==null || available>best.available || available==best.available && id.compareTo(best.holder.id().identifier().toString())<0)
                    best=new Choice(holder,r,stack,available);
            }
        }
        return best;
    }
    private Receipt plan() {
        choice=select(table==null ? 2 : 3);
        if (choice==null) return missingRecipe();
        var requirements=choice.recipe.placementInfo().ingredients().stream().map(i ->
                i.items().limit(12).map(h -> h.unwrapKey().orElseThrow().identifier().toString()).toList()).toList();
        return Receipt.verified(Map.of("recipe",choice.holder.id().identifier().toString(),"perCraft",choice.display.getCount(),
                "craftsNeeded",Math.ceilDiv(amount,choice.display.getCount()),"availableCraftsCappedAtGoal",choice.available,
                "gridWidth",table==null?2:3,"ingredientChoicesPerSlotSample",requirements,"includesGroundSample",pickup));
    }

    boolean requiresTable() { return select(2)==null && select(3)!=null; }

    private Receipt missingRecipe() {
        if (table==null && select(3)!=null)
            return Receipt.blocked("CRAFTING_TABLE_REQUIRED", Map.of("output",output,"requested",amount,"requiredGridWidth",3));
        return stop("NO_PLACEABLE_RECIPE_FOR_GRID");
    }

    public static boolean deferPickup(Player player,ItemEntity entity) {
        CraftWork job=collectors.get(player);
        return job!=null && job.accepting!=entity;
    }
    public static boolean feedingPickup(Player player) { return collectors.containsKey(player); }
    private void collect() {
        var ingredients=choice.recipe.placementInfo().ingredients();
        // Leave abundant ingredients on the ground so they cannot fill every free backpack slot.
        var available=new HashMap<net.minecraft.world.item.Item,Integer>();
        for (var s:actor.getInventory().getNonEquipmentItems())
            if (!s.isEmpty() && !PortableStorage.reserved(s)) available.merge(s.getItem(),s.getCount(),Integer::sum);
        for (var entity:ground(e -> !e.hasPickUpDelay() && (!station||CraftBatch.usable(e.getItem())&&exactInputs.contains(WorldAccess.item(e.getItem()))) && (station||available.getOrDefault(e.getItem().getItem(),0)<ingredients.size())
                && ingredients.stream().anyMatch(i->i.test(e.getItem())),32)) {
            var stack=entity.getItem().copy();
            if (!station&&available.getOrDefault(stack.getItem(),0)>=ingredients.size()) continue;
            int before=count(stack);
            accepting=entity;
            try { entity.playerTouch(actor); }
            finally { accepting=null; }
            int received=Math.max(0,count(stack)-before);
            pickedUp+=received;
            available.merge(stack.getItem(),received,Integer::sum);
        }
    }
    private int count(ItemStack stack) {
        return actor.getInventory().getNonEquipmentItems().stream().filter(s->ItemStack.isSameItemSameComponents(s,stack)).mapToInt(ItemStack::getCount).sum();
    }
    private boolean roomFor(ItemStack outputStack,List<ItemStack> remainders) {
        var slots=actor.getInventory().getNonEquipmentItems().stream().map(ItemStack::copy).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        var incoming=new ArrayList<>(remainders);
        if (delivery.equals("inventory")) incoming.add(outputStack);
        for (var stack:incoming) {
            int left=stack.getCount();
            for (int i=0;i<slots.size() && left>0;i++) {
                var s=slots.get(i);
                if (!s.isEmpty() && !ItemStack.isSameItemSameComponents(s,stack)) continue;
                int n=Math.min(left,stack.getMaxStackSize()-s.getCount());
                slots.set(i,stack.copyWithCount(s.getCount()+n));
                left-=n;
            }
            if (left>0) {
                var portable=PortableStorage.of(actor.getInventory());
                if (stack!=outputStack || portable==null || !portable.fits(actor,stack,left)) return false;
            }
        }
        return true;
    }

    @Override public Receipt tick() {
        if (world!=actor.level() || actor!=body.player()) return stop("BODY_CHANGED");
        if (menu==null) {
            if (actor.containerMenu!=actor.inventoryMenu || !actor.inventoryMenu.getCarried().isEmpty()) return stop("MENU_BUSY");
            if (pickup || delivery.equals("drop")) collectors.put(actor,this);
            if (!station && walk==null && table!=null) walk=new Navigation(body,table,Navigation.Mode.TOUCH,"minecraft:crafting_table");
            if (walk!=null) {
                var arrival=walk.tick();
                if (arrival==null || !arrival.state().equals("verified")) return arrival;
            }
            choice=select(table==null ? 2 : 3);
            if (choice==null) return missingRecipe();
            if (table!=null) {
                var state=WorldAccess.state(world,table);
                if (state==null || !state.is(Blocks.CRAFTING_TABLE) || !world.mayInteract(actor,table)) return stop("TABLE_UNAVAILABLE");
                var provider=state.getMenuProvider(world,table);
                if (provider==null || actor.openMenu(provider).isEmpty()) return stop("TABLE_OPEN_FAILED");
                ownsMenu=true;
            }
            if (!(actor.containerMenu instanceof AbstractCraftingMenu crafting)) return stop("EXPECTED_CRAFTING_MENU");
            menu=crafting;
            if (menu.getInputGridSlots().stream().anyMatch(Slot::hasItem)) return stop("GRID_ALREADY_IN_USE");
            ownsGrid=true;
            if(station)return null;
        }
        if (actor.containerMenu!=menu || !menu.stillValid(actor) || !menu.getCarried().isEmpty()) return stop("MENU_CHANGED");
        // Bound work per server tick, including continuous feed from dispensers.
        if(station){
            int prior=pickedUp;collect();
            if(prior==pickedUp)stationIdle++;else stationIdle=0;
        }
        long until=System.nanoTime()+3_000_000L;
        for (int batch=0;(station?batch==0||System.nanoTime()<until:batch<4) && crafted<amount;batch++) {
            var stock=new StackedItemContents();
            actor.getInventory().fillStackedContents(stock);
            if (!stock.canCraft(choice.recipe,null)) {
                if (waiting==0 || waiting%5==0) {
                    if (pickup&&!station) collect();
                    stock.clear();
                    actor.getInventory().fillStackedContents(stock);
                }
                if (!stock.canCraft(choice.recipe,null)) return station?stationIdle<300?null:stop("MATERIAL_FEED_EXHAUSTED"):waiting++<waitLimit ? null : stop("MATERIAL_FEED_EXHAUSTED");
            }
            waiting=0;
            inputSlots.clear();
            if (exactInputs==null) menu.handlePlacement(false,false,choice.holder,world,actor.getInventory());
            else if (!placeExact()) return stop("BATCH_INGREDIENT_CHANGED");
            var result=menu.getResultSlot();
            var stack=result.getItem().copy();
            if (stack.isEmpty() || !output.equals(WorldAccess.item(stack)) || !ItemFacts.matches(world,stack,components))
                return stop("RESULT_MISMATCH");
            var grid=menu.getInputGridSlots().stream().map(Slot::getItem).toList();
            var input=CraftingInput.of(menu.getGridWidth(),menu.getGridHeight(),grid);
            if (!choice.recipe.matches(input,world) || !ItemStack.matches(choice.recipe.assemble(input),stack))
                return stop("RECIPE_CHANGED");
            if (!roomFor(stack,choice.recipe.getRemainingItems(input))) return stop("INVENTORY_FULL");
            var ingredients=grid.stream().map(s->ItemFacts.stack(world,s)).toList();
            if(body.operations!=null&&(!station||crafted==0))body.operations.intent(station?"craft.station":"craft",Map.of(
                    "item",output,"count",stack.getCount(),"ingredients",ingredients,"delivery",delivery,
                    "held",locations(stack)));
            menu.clicked(result.index,0,ContainerInput.PICKUP,actor);
            var cursor=menu.getCarried();
            if (!ItemStack.matches(stack,cursor)) return stop("EFFECT_UNCONFIRMED");
            crafted+=cursor.getCount();
            var detail=new LinkedHashMap<String,Object>();
            detail.put("stack",ItemFacts.stack(world,stack));
            detail.put("ingredients",ingredients);
            detail.put("sourceSlots",inputSlots);
            detail.put("recipe",choice.holder.id().identifier().toString());
            detail.put("delivery",delivery);
            if (delivery.equals("drop")) {
                var emitted=actor.drop(cursor.copy(),false,Prediction.SERVER_ONLY);
                if (emitted==null) {
                    detail.put("unconfirmed",stack.getCount());
                    if(body.operations!=null)body.operations.crafted(output,stack.getCount(),detail);
                    return stop("DROP_FAILED");
                }
                detail.put("entity",emitted.getStringUUID());
                if(body.operations!=null){
                    if(station)body.operations.stationDrop(choice.holder.id().identifier().toString(),output,stack.getCount(),
                            inputSlots,ingredients,emitted.getStringUUID());
                    else body.operations.crafted(output,stack.getCount(),detail);
                }
                dropped+=cursor.getCount();
                menu.setCarried(ItemStack.EMPTY);
            } else {
                int n=cursor.getCount();
                var before=locations(stack);
                actor.getInventory().add(cursor);
                if (!cursor.isEmpty()) {
                    var portable=PortableStorage.of(actor.getInventory());
                    if (portable!=null) portable.storeOverflow(actor,cursor);
                }
                var delta=locations(stack);
                before.forEach((slot,count)->delta.merge(slot,-count,Integer::sum));
                delta.values().removeIf(v->v==0);
                int confirmed=delta.values().stream().mapToInt(Integer::intValue).sum();
                detail.put("destinationSlots",delta);
                detail.put("stored",confirmed);
                detail.put("unconfirmed",Math.max(0,n-confirmed));
                if(confirmed!=n-cursor.getCount()||delta.values().stream().anyMatch(v->v<0)){
                    if(body.operations!=null)body.operations.record("craft.unconfirmed",detail);
                    return stop("EFFECT_UNCONFIRMED");
                }
                if(body.operations!=null)body.operations.crafted(output,n,detail);
                kept+=confirmed;
                int main=delta.entrySet().stream().filter(e->e.getKey().startsWith("pack/")).mapToInt(Map.Entry::getValue).sum();
                inPack+=main;
                inPocket+=confirmed-main;
                if (!cursor.isEmpty()) return stop("INVENTORY_FULL");
                menu.setCarried(ItemStack.EMPTY);
            }
            for (Slot slot:menu.getInputGridSlots()) if (slot.hasItem()) {
                menu.clicked(slot.index,0,ContainerInput.QUICK_MOVE,actor);
                if (slot.hasItem()) return stop("REMAINDER_NEEDS_SPACE");
            }
        }
        if(station&&stationIdle<300)return null;
        return crafted>=amount ? Receipt.verified(progress()) : null;
    }
    // Recipe-book autofill may consume a reserved member of a tag (e.g. stripped logs).
    // Use ordinary menu clicks and still verify the live recipe and result slot above.
    private boolean placeExact() {
        var placement=choice.recipe.placementInfo();
        var grid=menu.getInputGridSlots();
        if (placement.ingredients().size()!=exactInputs.size() || grid.stream().anyMatch(Slot::hasItem)) return false;
        int width=choice.recipe instanceof ShapedRecipe r?r.getWidth():menu.getGridWidth();
        var indices=placement.slotsToIngredientIndex();
        for (int i=0;i<indices.size();i++) {
            int index=indices.getInt(i);
            if (index<0) continue;
            String item=exactInputs.get(index);
            var dest=grid.get(i/width*menu.getGridWidth()+i%width);
            var source=menu.slots.stream().filter(s->s.container==actor.getInventory() && s.getContainerSlot()<36
                    && !body.cargoSlot().test(s.getContainerSlot()) && CraftBatch.usable(s.getItem()) && item.equals(WorldAccess.item(s.getItem()))
                    && placement.ingredients().get(index).test(s.getItem()) && s.mayPickup(actor)).findFirst().orElse(null);
            if (source==null || !dest.mayPlace(source.getItem())) return false;
            inputSlots.merge(source.getContainerSlot(),1,Integer::sum);
            menu.clicked(source.index,0,ContainerInput.PICKUP,actor);
            menu.clicked(dest.index,1,ContainerInput.PICKUP,actor);
            if (!menu.getCarried().isEmpty()) menu.clicked(source.index,0,ContainerInput.PICKUP,actor);
            if (!menu.getCarried().isEmpty() || !dest.hasItem() || !item.equals(WorldAccess.item(dest.getItem()))) return false;
        }
        return true;
    }

    private Receipt stop(String reason) {
        return crafted>0 || pickedUp>0 ? Receipt.partial(reason,progress()) : Receipt.blocked(reason,progress());
    }
    @Override public Object progress() {
        return Map.of("output",output,"requested",amount,"recipe",choice==null?"":choice.holder.id().identifier().toString(),
                "crafted",crafted,"stored",kept,"ejected",dropped,"pickedUpIngredients",pickedUp,"idleTicks",waiting,"delivery",delivery,"storage",Map.of("pack",inPack,"portable",inPocket,"unconfirmed",crafted-kept-dropped));
    }
    @Override public void cancel() {
        collectors.remove(actor,this);
        if (walk!=null) walk.cancel();
        if (ownsGrid && !ownsMenu && actor.containerMenu==menu && menu.getCarried().isEmpty()) {
            for (Slot slot:menu.getInputGridSlots()) if (slot.hasItem())
                menu.clicked(slot.index,0,ContainerInput.QUICK_MOVE,actor);
        }
        if (ownsMenu && actor.containerMenu==menu) actor.closeContainer();
    }
}
