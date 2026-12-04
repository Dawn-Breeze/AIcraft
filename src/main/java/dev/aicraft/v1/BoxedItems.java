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

    static Box contents(ItemStack stack) {
        if (!(stack.getItem() instanceof BlockItem item) || !(item.getBlock() instanceof ShulkerBoxBlock)) return null;
        var contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) return null;
        var items = contents.nonEmptyItemCopyStream().toList();
        if (items.isEmpty()) return null;
        String id = WorldAccess.item(items.getFirst());
        int count = 0;
        boolean full = items.size() == 27;
        for (var slot : items) {
            if (!id.equals(WorldAccess.item(slot))) return null;
            count += slot.getCount();
            full &= slot.getCount() >= slot.getMaxStackSize();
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
