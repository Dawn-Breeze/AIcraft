package dev.aicraft.v1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Upper-word (hypernym) resolution for world queries.
 *
 * <p>The model speaks Chinese and mixes strict names with hypernyms: 「容器」 covers chests,
 * barrels and hoppers; 「箱子」 is only chest-like blocks (a barrel is not a chest); 「木桶」 is
 * only a barrel. Resolving a word to an explicit block set here keeps the interpretation on the
 * server (deterministic, auditable) instead of relying on the model to expand it, and the receipt
 * echoes back what the word was expanded into.
 */
final class Vocabulary {
    record Group(String id, String label, List<String> aliases, List<String> blocks, boolean containers) {
        boolean hypernym() { return blocks.isEmpty() && containers; }

        Predicate<BlockState> filter() {
            if (hypernym()) return state -> state.hasBlockEntity();
            var ids = new java.util.HashSet<String>(blocks);
            return state -> ids.contains(WorldAccess.id(state));
        }
    }

    private static final Map<String, Group> BY_ALIAS = new LinkedHashMap<>();
    private static final List<Group> GROUPS = new ArrayList<>();

    static {
        // containers: the hypernym is resolved at scan time by "block entity implements Container".
        group("container", "容器", List.of("容器", "所有容器", "储物", "仓储", "container", "containers"), List.of(), true);
        group("storage", "存储容器", List.of("存储容器", "储物容器", "仓库容器", "storage"),
                union(List.of("minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel", "minecraft:hopper",
                        "minecraft:dropper", "minecraft:dispenser", "minecraft:crafter", "minecraft:decorated_pot",
                        "minecraft:chiseled_bookshelf", "minecraft:ender_chest"), shulkerBoxes()), true);
        group("processing", "加工容器", List.of("加工容器", "加工台", "炉子"),
                List.of("minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker", "minecraft:brewing_stand"), true);
        group("chest", "箱子", List.of("箱子", "储物箱", "木箱", "chest", "chests"),
                List.of("minecraft:chest", "minecraft:trapped_chest"), true);
        group("barrel", "木桶", List.of("木桶", "桶子", "barrel", "barrels"), List.of("minecraft:barrel"), true);
        group("hopper", "漏斗", List.of("漏斗", "hopper", "hoppers"), List.of("minecraft:hopper"), true);
        group("shulker", "潜影盒", List.of("潜影盒", "盒子", "shulker", "shulker_box"), shulkerBoxes(), true);
        group("ender_chest", "末影箱", List.of("末影箱", "末影箱子", "ender_chest"), List.of("minecraft:ender_chest"), true);
        group("furnace", "熔炉", List.of("熔炉", "furnace"), List.of("minecraft:furnace"), true);
        group("blast_furnace", "高炉", List.of("高炉", "blast_furnace"), List.of("minecraft:blast_furnace"), true);
        group("smoker", "烟熏炉", List.of("烟熏炉", "smoker"), List.of("minecraft:smoker"), true);
        group("brewing_stand", "酿造台", List.of("酿造台", "brewing_stand"), List.of("minecraft:brewing_stand"), true);
        group("dispenser", "发射器", List.of("发射器", "dispenser"), List.of("minecraft:dispenser"), true);
        group("dropper", "投掷器", List.of("投掷器", "dropper"), List.of("minecraft:dropper"), true);
        group("crafter", "合成器", List.of("合成器", "crafter"), List.of("minecraft:crafter"), true);
        group("workstation", "工作台", List.of("工作台", "工作站", "workstation"),
                List.of("minecraft:crafting_table", "minecraft:stonecutter", "minecraft:loom", "minecraft:cartography_table",
                        "minecraft:fletching_table", "minecraft:smithing_table", "minecraft:anvil", "minecraft:chipped_anvil",
                        "minecraft:damaged_anvil", "minecraft:enchanting_table", "minecraft:grindstone"), false);
    }

    private Vocabulary() {}

    private static void group(String id, String label, List<String> aliases, List<String> blocks, boolean containers) {
        var group = new Group(id, label, aliases, List.copyOf(blocks), containers);
        GROUPS.add(group);
        BY_ALIAS.put(id, group);
        BY_ALIAS.put(id.toLowerCase(Locale.ROOT), group);
        for (String alias : aliases) BY_ALIAS.put(alias, group);
    }

    private static List<String> union(List<String> head, List<String> tail) {
        var all = new ArrayList<String>(head);
        all.addAll(tail);
        return all;
    }

    private static List<String> shulkerBoxes() {
        var boxes = new ArrayList<String>();
        for (var key : BuiltInRegistries.BLOCK.keySet()) {
            var id = key.toString();
            if (id.endsWith("_shulker_box") || id.equals("minecraft:shulker_box")) boxes.add(id);
        }
        if (boxes.isEmpty()) boxes.add("minecraft:shulker_box");
        return boxes;
    }

    /** Resolve one word to a group, or throw a self-correcting error listing what is known. */
    static Group resolve(String term) {
        var group = BY_ALIAS.get(term);
        if (group == null) group = BY_ALIAS.get(term.toLowerCase(Locale.ROOT));
        if (group == null) {
            var known = new ArrayList<String>();
            for (var candidate : GROUPS) known.add(candidate.label() + "=" + candidate.id());
            throw new IllegalArgumentException("UNKNOWN_GROUP " + term + "; known=[" + String.join(",", known) + "]");
        }
        return group;
    }

    /** Echo of the interpretation, so the model can see exactly what the word expanded into. */
    static Map<String, Object> describe(Group group) {
        var map = new LinkedHashMap<String, Object>();
        map.put("term", group.label());
        map.put("id", group.id());
        map.put("kind", group.hypernym() ? "hypernym_runtime" : "block_set");
        map.put("blocks", group.blocks());
        map.put("containers", group.containers());
        return map;
    }

    /** Known groups, for the tool description and for knowledge.lookup. */
    static List<Map<String, Object>> catalogue() {
        var list = new ArrayList<Map<String, Object>>();
        for (var group : GROUPS) {
            var map = new TreeMap<String, Object>();
            map.put("id", group.id());
            map.put("label", group.label());
            map.put("aliases", group.aliases());
            map.put("blocks", group.blocks());
            map.put("containers", group.containers());
            list.add(map);
        }
        return list;
    }

    static Set<String> aliases() { return BY_ALIAS.keySet(); }
}
