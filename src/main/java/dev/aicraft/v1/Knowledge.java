package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;

final class Knowledge {
    private static final Pattern SELECTOR = Pattern.compile("(?<![a-zA-Z0-9_.:-])(?:[#&][a-z0-9_.:/-]+|@(?:[a-z0-9_.-]+|原版)|[a-z0-9_.-]+:[a-z0-9_./-]+)");
    private static final Map<String, Registry<?>> REGISTRIES = Map.of(
            "block", BuiltInRegistries.BLOCK, "item", BuiltInRegistries.ITEM,
            "fluid", BuiltInRegistries.FLUID, "entity_type", BuiltInRegistries.ENTITY_TYPE,
            "mob_effect", BuiltInRegistries.MOB_EFFECT);
    private static final int GROUP_LIMIT = 12, MATCH_LIMIT = 12, ENTRY_LIMIT = 12;

    record Entry(String id, String name, List<String> kinds, String description, List<String> names,
                 String englishName, String qualifier, JsonObject components) {
        Entry(String id, String name, List<String> kinds, String description, List<String> names) {
            this(id, name, kinds, description, names, null, null, null);
        }
    }
    record Candidate(String id, String name, List<String> kinds, String description,
                     String englishName, String qualifier, JsonObject components) {}
    record Hit(int start, int end, String text, boolean whole, List<Candidate> candidates, int omittedCandidates) {}
    record Group(int start, int end, String text, List<Hit> matches, int omittedMatches) {}
    record Hints(String version, List<Group> groups, int omittedGroups) {}
    private record Span(int start, int end, List<Entry> entries) {}
    private static final class Node {
        final Map<Character, Node> next = new HashMap<>();
        final List<Entry> entries = new ArrayList<>();
    }
    private final Node root = new Node();
    private final List<Entry> entries;
    private final Map<String, List<Entry>> byId = new HashMap<>();
    private final Map<String, List<Entry>> byPotion = new HashMap<>();
    private final RecipeKnowledge recipes;
    final String version;

    Knowledge() {
        try (var stream = Knowledge.class.getResourceAsStream("/aicraft/knowledge-26.3.json")) {
            if (stream == null) throw new IllegalStateException("KNOWLEDGE_RESOURCE_MISSING");
            var data = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            version = data.get("version").getAsString();
            recipes = new RecipeKnowledge(data);
            entries = java.util.Arrays.asList(AICraft.JSON.fromJson(data.get("terms"), Entry[].class));
        } catch (java.io.IOException error) { throw new IllegalStateException("KNOWLEDGE_RESOURCE_UNAVAILABLE", error); }
        for (var entry : entries) {
            if (entry.components() != null && entry.components().has("potion_contents")) {
                var potion = entry.components().getAsJsonObject("potion_contents").get("potion").getAsString();
                if (!BuiltInRegistries.POTION.containsKey(Identifier.parse(potion))) continue;
                byPotion.computeIfAbsent(potion, ignored -> new ArrayList<>()).add(entry);
            }
            byId.computeIfAbsent(entry.id(), ignored -> new ArrayList<>()).add(entry);
            for (String name : entry.names()) {
                Node node = root;
                for (int i = 0; i < name.length(); i++) {
                    node = node.next.computeIfAbsent(Character.toLowerCase(name.charAt(i)), ignored -> new Node());
                }
                if (!node.entries.contains(entry)) node.entries.add(entry);
            }
        }
    }

    Hints hints(String text) {
        var spans = new ArrayList<Span>();
        boolean[] reserved = new boolean[text.length()];
        var matcher = SELECTOR.matcher(text);
        while (matcher.find()) {
            var found = select(matcher.group());
            if (!found.isEmpty()) spans.add(new Span(matcher.start(), matcher.end(), found));
            java.util.Arrays.fill(reserved, matcher.start(), matcher.end(), true);
        }
        for (int start = 0; start < text.length(); start++) {
            if (reserved[start] || start > 0 && asciiWord(text.charAt(start)) && asciiWord(text.charAt(start - 1))) continue;
            Node node = root;
            for (int end = start; end < text.length() && !reserved[end]; end++) {
                node = node.next.get(Character.toLowerCase(text.charAt(end)));
                if (node == null) break;
                int after = end + 1;
                if (!node.entries.isEmpty() && (after == text.length() || !asciiWord(text.charAt(end)) || !asciiWord(text.charAt(after)))) {
                    spans.add(new Span(start, after, node.entries));
                }
            }
        }
        var forms = new ArrayList<Span>();
        for (var span : spans) {
            for (String prefix : BoxedItems.prefixes()) {
                int start = span.start();
                while (start > 0 && Character.isWhitespace(text.charAt(start-1))) start--;
                start -= prefix.length();
                if (start < 0 || !text.startsWith(prefix, start)) continue;
                var term = BoxedItems.term(text.substring(start, span.end()));
                var decorated = formed(term, span.entries());
                if (!decorated.isEmpty()) forms.add(new Span(start, span.end(), decorated));
            }
        }
        spans.addAll(forms);
        for (String prefix : BoxedItems.prefixes()) {
            for (int at=text.indexOf(prefix); at>=0; at=text.indexOf(prefix,at+prefix.length())) {
                final int offset=at;
                if (forms.stream().noneMatch(form -> form.start()<=offset && offset<form.end())) {
                    spans.add(new Span(at,at+prefix.length(),List.of(formEntry(BoxedItems.term(prefix)))));
                }
            }
        }
        spans.sort(Comparator.comparingInt(Span::start).thenComparing(Comparator.comparingInt(Span::end).reversed()));
        var groups = new ArrayList<Group>();
        int total = 0;
        for (int i = 0; i < spans.size();) {
            int start = spans.get(i).start(), end = spans.get(i).end(), next = i + 1;
            while (next < spans.size() && spans.get(next).start() < end) end = Math.max(end, spans.get(next++).end());
            if (total++ < GROUP_LIMIT) {
                final int groupEnd = end;
                var hits = spans.subList(i, next).stream()
                        .sorted(Comparator.comparingInt((Span s) -> s.end() - s.start()).reversed().thenComparingInt(Span::start))
                        .limit(MATCH_LIMIT).map(s -> hit(text, s, start, groupEnd)).toList();
                groups.add(new Group(start, end, text.substring(start, end), hits, next - i - hits.size()));
            }
            i = next;
        }
        return new Hints(version, groups, total - groups.size());
    }

    private Hit hit(String text, Span span, int start, int end) {
        var candidates = candidates(span.entries());
        return new Hit(span.start(), span.end(), text.substring(span.start(), span.end()),
                span.start() == start && span.end() == end, candidates.stream().limit(ENTRY_LIMIT).toList(),
                Math.max(0, candidates.size() - ENTRY_LIMIT));
    }

    private static boolean asciiWord(char value) {
        return value >= 'A' && value <= 'Z' || value >= 'a' && value <= 'z'
                || value >= '0' && value <= '9' || value == '_';
    }

    Map<String, Object> lookup(String query, String kind, int offset) {
        var matches = candidates(select(query)).stream().filter(c -> kind == null || c.kinds().contains(kind)).toList();
        var results = new LinkedHashMap<String, Object>();
        results.put("query", query);
        results.put("version", version);
        results.put("matched", matches.size());
        results.put("ambiguous", matches.size() > 1);
        int start = Math.min(offset, matches.size()), end = Math.min(start + 24, matches.size());
        results.put("results", matches.subList(start, end));
        results.put("truncated", end < matches.size() || offset != 0);
        if (end < matches.size()) results.put("nextOffset", end);
        return results;
    }

    Map<String, Object> recipes(String output, String type, JsonObject components, int offset) {
        if (output!=null && !BoxedItems.term(output.strip()).form().equals(BoxedItems.LOOSE)) {
            return Map.of("output",output,"status","PACKAGED_ITEM","hint","先制作散装物品，再装入潜影盒。盒装和满盒属于库存形式。");
        }
        if (output == null || output.startsWith("&") || output.indexOf(':') >= 0) {
            if (output != null) {
                var id = Identifier.tryParse(output.startsWith("&") ? output.substring(1) : output);
                if (id == null) throw new IllegalArgumentException("INVALID_ID output");
                output = id.toString();
            }
            return recipes.find(output, type, components, offset);
        }
        var id = Identifier.tryParse(output);
        if (id != null && BuiltInRegistries.ITEM.containsKey(id)) {
            return recipes.find(id.toString(), type, components, offset);
        }
        var matches = candidates(select(output)).stream().filter(c -> c.kinds().contains("item")).toList();
        if (components != null && matches.size() > 1) {
            var narrowed = matches.stream().filter(c -> RecipeKnowledge.matches(c.components(), components)).toList();
            if (!narrowed.isEmpty()) matches = narrowed;
        }
        if (matches.size() == 1) {
            var match = matches.getFirst();
            return recipes.find(match.id(), type, components == null ? match.components() : components, offset);
        }
        return Map.of("source", "bundled_vanilla_26.3", "query", output,
                "status", matches.isEmpty() ? "OUTPUT_NOT_FOUND" : "AMBIGUOUS_OUTPUT",
                "matched", matches.size(), "candidates", matches.stream().limit(12).toList());
    }

    private List<Entry> select(String raw) {
        var term=BoxedItems.term(raw.strip());
        if (!term.prefix().isEmpty()) {
            if (term.name().isEmpty()) return List.of(formEntry(term));
            return formed(term,select(term.name()));
        }
        String query = raw.toLowerCase(Locale.ROOT);
        if (query.startsWith("@")) {
            String namespace = query.substring(1);
            if (namespace.equals("原版")) namespace = "minecraft";
            String prefix = namespace + ":";
            var found = new ArrayList<>(entries.stream().filter(e -> e.id().startsWith(prefix)).toList());
            if (!namespace.equals("minecraft")) {
                REGISTRIES.forEach((kind, registry) -> registry.keySet().stream().sorted().map(Identifier::toString)
                        .filter(id -> id.startsWith(prefix)).forEach(id ->
                                found.add(new Entry(id, id, List.of(kind), "运行时注册表中的条目。", List.of()))));
            }
            return found;
        }
        if (query.startsWith("%")) {
            String name = query.substring(1);
            return entries.stream().filter(e -> e.kinds().contains("creative_tab"))
                    .filter(e -> e.name().equalsIgnoreCase(name) || e.id().equalsIgnoreCase(name)).toList();
        }
        boolean tag = query.startsWith("#");
        boolean explicit = tag || query.startsWith("&") || query.contains(":");
        if (explicit) {
            String value = tag || query.startsWith("&") ? query.substring(1) : query;
            var id = Identifier.tryParse(value);
            if (id != null) {
                var found = new ArrayList<>(byId.getOrDefault(id.toString(), List.of()).stream()
                        .filter(e -> e.kinds().stream().allMatch(k -> k.endsWith("_tag") == tag)).toList());
                if (!tag) byPotion.getOrDefault(id.toString(), List.of()).stream()
                        .filter(e -> !found.contains(e)).forEach(found::add);
                var live = REGISTRIES.entrySet().stream().filter(e -> tag ? hasTag(e.getValue(), id) : e.getValue().containsKey(id))
                        .map(e -> tag ? e.getKey() + "_tag" : e.getKey()).sorted()
                        .filter(k -> found.stream().noneMatch(record -> record.kinds().contains(k))).toList();
                if (!live.isEmpty()) found.add(new Entry(id.toString(), id.toString(), live, "运行时注册表中的条目。", List.of()));
                if (!found.isEmpty()) return found;
            }
            if (!tag) return List.of();
            query = query.substring(1);
        }
        Node node = root;
        for (int i = 0; i < query.length(); i++) {
            node = node.next.get(Character.toLowerCase(query.charAt(i)));
            if (node == null) return List.of();
        }
        return tag ? node.entries.stream().filter(e -> e.kinds().stream().anyMatch(k -> k.endsWith("_tag"))).toList() : node.entries;
    }

    String itemId(String raw) {
        var direct=Identifier.tryParse(raw.startsWith("&") ? raw.substring(1) : raw);
        if (direct!=null && BuiltInRegistries.ITEM.containsKey(direct)) return direct.toString();
        var matches=select(raw).stream().filter(e -> e.kinds().contains("item"))
                .map(Entry::id).distinct().toList();
        if (matches.size()!=1) throw new IllegalArgumentException("无法唯一识别物品 "+raw+"，请填写物品 ID。");
        return matches.getFirst();
    }

    List<String> itemSuggestions(String query) {
        var term=BoxedItems.term(query);
        String prefix=term.name().toLowerCase(Locale.ROOT);
        var result=new java.util.LinkedHashSet<String>();
        if (term.prefix().isEmpty()) BoxedItems.prefixes().stream().filter(label -> label.startsWith(prefix)).forEach(result::add);
        entries.stream().filter(entry -> entry.kinds().contains("item"))
                .flatMap(entry -> java.util.stream.Stream.of(entry.name(),entry.id()))
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix)).distinct().limit(48)
                .map(name -> term.prefix()+name).forEach(result::add);
        return List.copyOf(result);
    }

    private static Entry formEntry(BoxedItems.Term term) {
        String description=switch (term.form()) {
            case BoxedItems.FULL -> "满盒潜影盒，27 个槽位全部达到内含物品的堆叠上限。";
            case BoxedItems.BOXED -> "装有同一种物品的潜影盒，数量按盒计算。";
            default -> "直接放在物品栏或容器槽中的散装物品，数量按件计算。";
        };
        return new Entry(term.form(),term.prefix(),List.of("item_form"),description,List.of());
    }

    private static List<Entry> formed(BoxedItems.Term term,List<Entry> items) {
        return items.stream().filter(entry -> entry.kinds().contains("item") && entry.components()==null)
                .map(entry -> term.form().equals(BoxedItems.LOOSE)
                        ? new Entry(entry.id(),term.prefix()+entry.name(),List.of("item"),formEntry(term).description(),List.of())
                        : new Entry("minecraft:shulker_box",term.prefix()+entry.name(),List.of("item"),
                                formEntry(term).description()+" 选择任意颜色时省略 item，只用 components 筛选。",
                                List.of(),null,term.form(),BoxedItems.filter(entry.id(),term.form())))
                .distinct().toList();
    }

    private static List<Candidate> candidates(List<Entry> items) {
        var result = new LinkedHashMap<String, Candidate>();
        for (Entry entry : items) {
            var kinds = entry.kinds().stream().filter(k -> valid(entry.id(), k)).toList();
            if (kinds.isEmpty()) continue;
            String key = entry.id() + "|" + kinds + "|" + entry.components();
            result.putIfAbsent(key, new Candidate(entry.id(), entry.name(), kinds, entry.description(),
                    entry.englishName(), entry.qualifier(), entry.components()));
        }
        return result.values().stream().sorted(Comparator.comparingInt(c ->
                "延长".equals(c.qualifier()) ? 1 : "强化".equals(c.qualifier()) ? 2 : 0)).toList();
    }

    private static boolean valid(String value, String kind) {
        var registry = REGISTRIES.get(kind.endsWith("_tag") ? kind.substring(0, kind.length() - 4) : kind);
        if (registry == null) return true;
        var id = Identifier.tryParse(value);
        return id != null && (kind.endsWith("_tag") ? hasTag(registry, id) : registry.containsKey(id));
    }

    private static <T> boolean hasTag(Registry<T> registry, Identifier id) {
        return registry.get(TagKey.create(registry.key(), id)).isPresent();
    }
}
