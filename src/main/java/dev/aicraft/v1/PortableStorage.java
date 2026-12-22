package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

/** Two explicitly bound pieces of equipment. Actual contents live in vanilla player data. */
public final class PortableStorage {
    private static final String MARKER = "aicraft:portable_storage";
    static final int PACK_SIZE = 36;
    private static final int POCKET_SIZE = 27;

    enum Pocket {
        SHULKER("shulker"), ENDER("ender");
        final String id;
        Pocket(String id) { this.id = id; }
        static Pocket parse(String id) {
            return switch (id) {
                case "shulker" -> SHULKER;
                case "ender" -> ENDER;
                default -> throw new IllegalArgumentException("EXPECTED_SHULKER_OR_ENDER");
            };
        }
    }

    private record Settings(boolean enabled, String shulker, String ender) {
        String token(Pocket pocket) { return pocket == Pocket.SHULKER ? shulker : ender; }
        Settings with(Pocket pocket, String token) {
            return pocket == Pocket.SHULKER ? new Settings(enabled,token,ender) : new Settings(enabled,shulker,token);
        }
    }

    record Slot(Container container, int index, String scope) {
        ItemStack stack() { return container.getItem(index); }
        void write(ItemStack stack) { container.setItem(index,stack); }
        Map<String,Object> evidence(ServerPlayer actor, ItemStack before) {
            return Map.of("scope",scope,"backpack",!scope.equals("world"),"slot",index,
                    "before",ItemFacts.stack(actor.level(),before),"after",ItemFacts.stack(actor.level(),stack()));
        }
    }

    private record Binding(int slot, ItemStack stack, String status) {}

    private final Path file;
    private Settings settings;

    PortableStorage(Path directory) {
        file = directory.resolve("portable-storage-v1.json");
        try {
            settings = Files.isRegularFile(file) ? AICraft.JSON.fromJson(Files.readString(file),Settings.class)
                    : new Settings(false,null,null);
            if (settings == null) throw new IllegalStateException("PORTABLE_STORAGE_CONFIG_INVALID");
        } catch (IOException error) {
            throw new IllegalStateException("PORTABLE_STORAGE_READ_FAILED",error);
        }
    }

    public static PortableStorage of(Inventory inventory) {
        return inventory instanceof PortableCarrier carrier ? carrier.aicraft$portableStorage() : null;
    }

    public static boolean reserved(ItemStack stack) { return marker(stack)!=null||RobotSupplies.bundled(stack); }

    private static String marker(ItemStack stack) {
        var data = stack.get(DataComponents.CUSTOM_DATA);
        return data == null ? null : data.copyTag().getString(MARKER).orElse(null);
    }

    private static boolean shulker(ItemStack stack) {
        return stack.getItem() instanceof BlockItem item && item.getBlock() instanceof ShulkerBoxBlock;
    }

    private static boolean boxed(ItemStack stack) {
        return shulker(stack) && stack.getOrDefault(DataComponents.CONTAINER,ItemContainerContents.EMPTY)
                .nonEmptyItemCopyStream().findAny().isPresent();
    }

    private static boolean accepts(Pocket pocket,ItemStack stack) {
        if (stack.isEmpty() || reserved(stack)) return false;
        return pocket == Pocket.ENDER || !shulker(stack) && stack.getItem().canFitInsideContainerItems();
    }

    boolean configured() { return settings.enabled() || settings.shulker() != null || settings.ender() != null; }
    boolean enabled() { return settings.enabled(); }

    void enabled(boolean enabled) { save(new Settings(enabled,settings.shulker(),settings.ender())); }

    void bind(ServerPlayer actor,Pocket pocket,int slot) {
        if (settings.token(pocket) != null) throw new IllegalArgumentException("PORTABLE_ALREADY_BOUND");
        var inventory = actor.getInventory();
        var stack = inventory.getItem(slot);
        boolean valid = pocket == Pocket.SHULKER ? shulker(stack) : stack.is(Items.ENDER_CHEST);
        if (!valid || stack.getCount() != 1 || reserved(stack)) throw new IllegalArgumentException("PORTABLE_EXPECTED_SINGLE_UNBOUND_ITEM");
        var tagged = stack.copy();
        var token = UUID.randomUUID().toString();
        CustomData.update(DataComponents.CUSTOM_DATA,tagged,data -> data.putString(MARKER,token));
        inventory.setItem(slot,tagged);
        try { save(settings.with(pocket,token)); }
        catch (RuntimeException error) { inventory.setItem(slot,stack); throw error; }
    }

    void release(ServerPlayer actor,Pocket pocket) {
        var binding = binding(actor,pocket);
        if (!binding.status().equals("ready")) throw new IllegalArgumentException("PORTABLE_"+binding.status().toUpperCase(java.util.Locale.ROOT));
        if (inspect(actor,pocket,binding).available() != POCKET_SIZE) throw new IllegalArgumentException("PORTABLE_EMPTY_BEFORE_RELEASE");
        var replacement = binding.stack().copy();
        var tag = replacement.get(DataComponents.CUSTOM_DATA).copyTag();
        tag.remove(MARKER);
        if (tag.isEmpty()) replacement.remove(DataComponents.CUSTOM_DATA);
        else replacement.set(DataComponents.CUSTOM_DATA,CustomData.of(tag));
        var inventory = actor.getInventory();
        inventory.setItem(binding.slot(),replacement);
        try { save(settings.with(pocket,null)); }
        catch (RuntimeException error) { inventory.setItem(binding.slot(),binding.stack()); throw error; }
    }

    private void save(Settings next) {
        var temp = file.resolveSibling("portable-storage-v1.pending");
        try {
            Files.writeString(temp,AICraft.JSON.toJson(next));
            try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException error) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
            settings = next;
        } catch (IOException error) {
            throw new IllegalStateException("PORTABLE_STORAGE_SAVE_FAILED",error);
        }
    }

    private Binding binding(ServerPlayer actor,Pocket pocket) {
        var token = settings.token(pocket);
        if (token == null) return new Binding(-1,ItemStack.EMPTY,"unbound");
        int seen = -1;
        var inventory = actor.getInventory();
        for (int slot=0;slot<PACK_SIZE;slot++) {
            var stack = inventory.getItem(slot);
            if (!token.equals(marker(stack))) continue;
            boolean valid = pocket == Pocket.SHULKER ? shulker(stack) : stack.is(Items.ENDER_CHEST);
            if (seen >= 0 || stack.getCount() != 1 || !valid) return new Binding(-1,ItemStack.EMPTY,"conflict");
            seen = slot;
        }
        return seen < 0 ? new Binding(-1,ItemStack.EMPTY,"missing") : new Binding(seen,inventory.getItem(seen),"ready");
    }

    java.util.List<ItemStack> displaySlots(ServerPlayer actor,Pocket pocket) {
        var link=binding(actor,pocket);
        if(link.slot()<0)return java.util.List.of();
        var contents=inspect(actor,pocket,link);
        return java.util.stream.IntStream.range(0,POCKET_SIZE).mapToObj(i->contents.getItem(i).copy()).toList();
    }

    Map<String,Object> status(ServerPlayer actor,boolean contents) {
        return Map.of("enabled",settings.enabled(),"shulker",status(actor,Pocket.SHULKER,contents),"ender",status(actor,Pocket.ENDER,contents));
    }

    private Map<String,Object> status(ServerPlayer actor,Pocket pocket,boolean contents) {
        var binding = binding(actor,pocket);
        if (binding.slot() < 0) return Map.of("state",binding.status());
        var view = inspect(actor,pocket,binding);
        var result = new LinkedHashMap<String,Object>();
        result.put("state",binding.status());
        result.put("backpackSlot",binding.slot());
        result.put("slotCount",POCKET_SIZE);
        result.put("availableSlots",view.available());
        result.put("items",view.countItems());
        if (contents) result.put("occupied",view.occupied());
        return result;
    }

    private View view(ServerPlayer actor,Pocket pocket) {
        if (!enabled()) return null;
        var binding = binding(actor,pocket);
        return binding.slot() < 0 ? null : inspect(actor,pocket,binding);
    }

    java.util.List<Container> pockets(ServerPlayer actor){
        var all=new java.util.ArrayList<Container>();
        for(var kind:Pocket.values()){var c=view(actor,kind);if(c!=null)all.add(c);}
        return all;
    }
    static String scope(Container c){
        return c instanceof View v?v.pocket.id:c instanceof Inventory?"pack":"world";
    }
    static java.util.List<Container> bags(ServerPlayer p){
        var list=new java.util.ArrayList<Container>();list.add(p.getInventory());
        var ext=of(p.getInventory());if(ext!=null)list.addAll(ext.pockets(p));return list;
    }
    static boolean tidy(ServerPlayer p,int free,java.util.function.Predicate<ItemStack> keep){
        var ext=of(p.getInventory());var inv=p.getInventory();
        int n=0;for(int i=0;i<36;i++)if(inv.getItem(i).isEmpty())n++;
        for(int i=35;i>=0&&ext!=null&&n<free;i--){
            var v=inv.getItem(i);if(v.isEmpty()||reserved(v)||keep.test(v))continue;
            var rest=v.copy();
            ext.storeOverflow(p,rest);
            if(!rest.isEmpty()&&!boxed(rest)){
                var ender=ext.view(p,Pocket.ENDER);
                if(ender!=null){
                    int dest=ProjectStock.spaceSlot(ender,rest);
                    if(dest>=0&&ender.getItem(dest).isEmpty()&&ender.canPlaceItem(dest,rest)){
                        ender.setItem(dest,rest.copy());rest=ItemStack.EMPTY;
                    }
                }
            }
            inv.setItem(i,rest);if(rest.isEmpty())n++;
        }
        return n>=free;
    }
    private View inspect(ServerPlayer actor,Pocket pocket,Binding binding) { return new View(actor,pocket,binding); }

    Slot destination(ServerPlayer actor,ItemStack stack,int amount) {
        var pocket = boxed(stack) ? Pocket.ENDER : Pocket.SHULKER;
        var view = accepts(pocket,stack) ? view(actor,pocket) : null;
        return view == null ? null : destination(view,pocket.id,stack,amount,POCKET_SIZE);
    }

    Slot source(ServerPlayer actor,String item,JsonObject components,int amount) {
        if (!enabled() || item == null && components == null) return null;
        for (var pocket : Pocket.values()) {
            var view = view(actor,pocket);
            if (view == null) continue;
            for (int slot=0;slot<POCKET_SIZE;slot++) {
                var stack = view.getItem(slot);
                if (stack.getCount() < amount || !accepts(pocket,stack) || item != null && !item.equals(WorldAccess.item(stack))
                        || !ItemFacts.matches(actor.level(),stack,components)) continue;
                return new Slot(view,slot,pocket.id);
            }
        }
        return null;
    }

    Slot findIn(ServerPlayer actor,Pocket pocket,java.util.function.Predicate<ItemStack> matches) {
        var view=view(actor,pocket);
        if (view==null) return null;
        for (int slot=0;slot<POCKET_SIZE;slot++) {
            var stack=view.getItem(slot);
            if (accepts(pocket,stack) && matches.test(stack)) return new Slot(view,slot,pocket.id);
        }
        return null;
    }

    void addCarried(ServerPlayer actor,Map<String,Integer> counts,java.util.function.Predicate<ItemStack> usable){
        var box=view(actor,Pocket.SHULKER);
        if(box==null)return;
        for(int i=0;i<POCKET_SIZE;i++){
            var s=box.getItem(i);
            if(accepts(Pocket.SHULKER,s)&&usable.test(s))counts.merge(WorldAccess.item(s),s.getCount(),Integer::sum);
        }
    }
    int countIn(ServerPlayer actor,Pocket pocket,java.util.function.Predicate<ItemStack> matches) {
        var view=view(actor,pocket);
        if (view==null) return 0;
        int total=0;
        for (int slot=0;slot<POCKET_SIZE;slot++) {
            var stack=view.getItem(slot);
            if (accepts(pocket,stack) && matches.test(stack)) total+=stack.getCount();
        }
        return total;
    }

    Map<String,Integer> count(ServerPlayer actor,String item,JsonObject components) {
        var counts = new LinkedHashMap<String,Integer>();
        for (var pocket : Pocket.values()) {
            counts.put(pocket.id,countIn(actor,pocket,
                    stack -> item.equals(WorldAccess.item(stack)) && ItemFacts.matches(actor.level(),stack,components)));
        }
        return counts;
    }

    boolean fits(ServerPlayer actor,ItemStack stack,int amount) {
        var pocket = boxed(stack) ? Pocket.ENDER : Pocket.SHULKER;
        var view = accepts(pocket,stack) ? view(actor,pocket) : null;
        if (view == null) return false;
        for (int slot=0;slot<POCKET_SIZE && amount>0;slot++) amount -= capacity(view,view.getItem(slot),stack);
        return amount<=0;
    }

    static Slot destination(Container container,String scope,ItemStack item,int amount,int size) {
        Slot empty = null;
        for (int i=0;i<size;i++) {
            var present = container.getItem(i);
            if (!container.canPlaceItem(i,item) || capacity(container,present,item) < amount) continue;
            if (!present.isEmpty()) return new Slot(container,i,scope);
            if (empty == null) empty = new Slot(container,i,scope);
        }
        return empty;
    }

    static int capacity(Container container,ItemStack present,ItemStack item) {
        if (!present.isEmpty() && !ItemStack.isSameItemSameComponents(present,item)) return 0;
        return Math.min(item.getMaxStackSize(),container.getMaxStackSize(item))-present.getCount();
    }

    /** Consumes the part of a stack that fits after the ordinary backpack is full. */
    public boolean storeOverflow(ServerPlayer actor,ItemStack stack) {
        if (stack.isEmpty() || !enabled() || !actor.isAlive()) return false;
        var pocket = boxed(stack) ? Pocket.ENDER : Pocket.SHULKER;
        if (!accepts(pocket,stack)) return false;
        var view = view(actor,pocket);
        if (view == null) return false;
        int count = stack.getCount();
        while (!stack.isEmpty()) {
            var slot = destination(view,pocket.id,stack,1,POCKET_SIZE);
            if (slot == null) break;
            int moved = Math.min(stack.getCount(),capacity(view,slot.stack(),stack));
            slot.write(stack.copyWithCount(slot.stack().getCount()+moved));
            stack.shrink(moved);
        }
        return stack.getCount() != count;
    }

    boolean putWhole(ServerPlayer actor,Pocket pocket,int slot) {
        var view=view(actor,pocket);
        var stack=actor.getInventory().getItem(slot);
        if(view==null||!accepts(pocket,stack))return false;
        var dest=destination(view,pocket.id,stack,stack.getCount(),POCKET_SIZE);
        return dest!=null && move(actor,pocket,true,slot,dest.index(),stack.getCount()).state().equals("verified");
    }

    Work.Receipt move(ServerPlayer actor,Pocket pocket,boolean storing,int packSlot,int innerSlot,int amount) {
        return move(actor,pocket,storing,packSlot,innerSlot,amount,i->false,null);
    }
    Work.Receipt move(ServerPlayer actor,Pocket pocket,boolean storing,int packSlot,int innerSlot,int amount,java.util.function.IntPredicate reservedSlot,String expected) {
        var view = view(actor,pocket);
        if (view == null) return Work.Receipt.blocked(enabled() ? "PORTABLE_"+binding(actor,pocket).status().toUpperCase(java.util.Locale.ROOT) : "PORTABLE_DISABLED");
        var inv=actor.getInventory();
        if(!storing&&innerSlot<0){
            for(int i=0;i<POCKET_SIZE;i++){
                var s=view.getItem(i);
                if(accepts(pocket,s)&&CraftBatch.usable(s)&&WorldAccess.item(s).equals(expected)&&s.getCount()>=amount){
                    innerSlot=i;break;
                }
            }
            if(innerSlot<0)return Work.Receipt.blocked("NO_MATCHING_PORTABLE_STACK",Map.of("item",expected,"required",amount));
        }
        if(!storing&&packSlot<0){
            var source=view.getItem(innerSlot);
            if(source.isEmpty())return Work.Receipt.blocked("SOURCE_TOO_SMALL");
            for(int i=0;i<36;i++){
                var stack=inv.getItem(i);
                if(reservedSlot.test(i)||reserved(stack)||!inv.canPlaceItem(i,source)||capacity(inv,stack,source)<amount)continue;
                if(stack.isEmpty()){if(packSlot<0)packSlot=i;}
                else if(ItemStack.isSameItemSameComponents(stack,source)){packSlot=i;break;}
            }
            if(packSlot<0)return Work.Receipt.blocked("DESTINATION_FULL");
        }
        if(reservedSlot.test(packSlot))return Work.Receipt.blocked("TRANSFER_CARGO_RESERVED");
        var regular = new Slot(inv,packSlot,"pack");
        var portable = new Slot(view,innerSlot,pocket.id);
        var from = storing ? regular : portable;
        var to = storing ? portable : regular;
        if(expected!=null&&!expected.equals(WorldAccess.item(from.stack())))return Work.Receipt.blocked("SOURCE_CHANGED");
        if (!accepts(pocket,from.stack())) return Work.Receipt.blocked(reserved(from.stack()) ? "PORTABLE_GEAR_PROTECTED" : "PORTABLE_ITEM_NOT_ALLOWED");
        if (from.stack().getCount() < amount) return Work.Receipt.blocked("SOURCE_TOO_SMALL",Map.of("source",ItemFacts.stack(actor.level(),from.stack())));
        if (capacity(to.container(),to.stack(),from.stack()) < amount) return Work.Receipt.blocked("DESTINATION_FULL",Map.of("destination",ItemFacts.stack(actor.level(),to.stack())));
        return ContainerWork.shift(actor,from,to,amount,new LinkedHashMap<>());
    }

    private static final class View extends SimpleContainer {
        private final ServerPlayer actor;
        private final Pocket pocket;
        private final Binding binding;

        View(ServerPlayer actor,Pocket pocket,Binding binding) {
            super(POCKET_SIZE);
            this.actor = actor;
            this.pocket = pocket;
            this.binding = binding;
            if (pocket == Pocket.SHULKER) {
                var items = NonNullList.withSize(POCKET_SIZE,ItemStack.EMPTY);
                binding.stack().getOrDefault(DataComponents.CONTAINER,ItemContainerContents.EMPTY).copyInto(items);
                for (int slot=0;slot<POCKET_SIZE;slot++) getItems().set(slot,items.get(slot));
            }
        }

        @Override public ItemStack removeItem(int slot,int amount){
            var copy=getItem(slot).copy();var out=copy.split(amount);setItem(slot,copy);return out;
        }
        @Override public ItemStack getItem(int slot) {
            return pocket == Pocket.ENDER ? actor.getEnderChestInventory().getItem(slot) : super.getItem(slot);
        }

        @Override public void setItem(int slot,ItemStack stack) {
            if (actor.getInventory().getItem(binding.slot()) != binding.stack()) throw new IllegalStateException("PORTABLE_HOST_CHANGED");
            if (pocket == Pocket.ENDER) {
                actor.getEnderChestInventory().setItem(slot,stack);
            } else {
                getItems().set(slot,stack);
                binding.stack().set(DataComponents.CONTAINER,ItemContainerContents.fromItems(getItems()));
                var readback = NonNullList.withSize(POCKET_SIZE,ItemStack.EMPTY);
                binding.stack().getOrDefault(DataComponents.CONTAINER,ItemContainerContents.EMPTY).copyInto(readback);
                getItems().set(slot,readback.get(slot));
            }
            actor.getInventory().setChanged();
        }

        @Override public boolean canPlaceItem(int slot,ItemStack stack) { return accepts(pocket,stack); }

        int available() {
            int empty = 0;
            for (int slot=0;slot<POCKET_SIZE;slot++) if (getItem(slot).isEmpty()) empty++;
            return empty;
        }

        int countItems() {
            int count = 0;
            for (int slot=0;slot<POCKET_SIZE;slot++) {
                var stack = getItem(slot);
                if (accepts(pocket,stack)) count += stack.getCount();
            }
            return count;
        }

        Map<Integer,Object> occupied() {
            var result = new LinkedHashMap<Integer,Object>();
            for (int slot=0;slot<POCKET_SIZE;slot++) {
                var stack = getItem(slot);
                if (!stack.isEmpty()) result.put(slot,Map.of("stack",ItemFacts.stack(actor.level(),stack),"managed",accepts(pocket,stack)));
            }
            return result;
        }
    }
}
