package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Map;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ShulkerBoxBlock;

final class BoxedItems {
    static final String FILTER = "boxed_contents";
    static final String LOOSE = "loose", BOXED = "boxed", FULL = "full_box";
    private static final List<String> PREFIXES = List.of("满盒装", "满盒", "盒装", "散装");

    private BoxedItems() {}

    record Term(String prefix, String name, String form) {}
    record Box(String item, int contents, boolean full) {}

    static List<String> prefixes() { return PREFIXES; }

    static Term term(String text) {
        for (String prefix : PREFIXES) {
            if (text.startsWith(prefix)) {
                return new Term(prefix, text.substring(prefix.length()).strip(),
                        prefix.startsWith("满") ? FULL : prefix.equals("盒装") ? BOXED : LOOSE);
            }
        }
        return new Term("", text, LOOSE);
    }

    static final String[] FORMS={"散货","不可堆叠","标准满盒64","标准满盒16","不可堆叠满盒","满杂盒","非满纯盒","非满杂盒","空盒","特殊满盒"};
    static boolean named(ItemStack s){return s.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME);}
    static boolean shulker(ItemStack s){return s.getItem() instanceof BlockItem b&&b.getBlock() instanceof ShulkerBoxBlock;}
    static boolean empty(ItemStack s){
        return shulker(s)&&s.getOrDefault(DataComponents.CONTAINER,net.minecraft.world.item.component.ItemContainerContents.EMPTY)
                .nonEmptyItemCopyStream().findAny().isEmpty();
    }
    static int form(ItemStack s){
        if(!shulker(s))return s.getMaxStackSize()==1?1:0;
        if(empty(s))return 8;
        var all=s.get(DataComponents.CONTAINER).nonEmptyItemCopyStream().toList();
        var first=all.getFirst();
        boolean full=all.size()==27&&all.stream().allMatch(v->v.getCount()==v.getMaxStackSize());
        boolean pure=all.stream().allMatch(v->ItemStack.isSameItemSameComponents(first,v));
        if(!full)return pure?6:7;
        if(!pure)return 5;
        if(first.getMaxStackSize()==1)return 4;
        if(named(s)||named(first))return 9;
        return switch(first.getMaxStackSize()){case 64->2;case 16->3;default->9;};
    }
    static boolean standard(ItemStack s){int f=form(s);return f==2||f==3;}
    static Box contents(ItemStack stack) {
        if (!(stack.getItem() instanceof BlockItem item) || !(item.getBlock() instanceof ShulkerBoxBlock)) return null;
        var contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) return null;
        var items = contents.nonEmptyItemCopyStream().toList();
        if (items.isEmpty()) return null;
        String id = WorldAccess.item(items.getFirst());
        int count = 0;
        boolean full = items.size()==27&&!named(stack)&&!named(items.getFirst())
                &&(items.getFirst().getMaxStackSize()==64||items.getFirst().getMaxStackSize()==16);
        for (var slot : items) {
            if (!id.equals(WorldAccess.item(slot))) return null;
            count += slot.getCount();
            full &= slot.getCount()==slot.getMaxStackSize()&&ItemStack.isSameItemSameComponents(items.getFirst(),slot);
        }
        return new Box(id, count, full);
    }

    static JsonObject filter(String item, String form) {
        return AICraft.JSON.toJsonTree(Map.of(FILTER, Map.of("item", item, "full", form.equals(FULL)))).getAsJsonObject();
    }

    static boolean matches(ItemStack stack, JsonObject fields) {
        var box = contents(stack);
        return box != null && box.item().equals(Tools.string(fields, "item", 128))
                && (!Tools.bool(fields, "full") || box.full());
    }
}
