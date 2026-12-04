package dev.aicraft.v1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Versioned vanilla definitions, indexed by exact output item and optional data components. */
final class RecipeKnowledge {
    private static final String BREWING = "minecraft:brewing";
    private static final String POTION_COMPONENT = "potion_contents";
    private static final int MAX_RESULT_BYTES = 2600;
    private record Potion(String item, String potion) {}
    private record Brew(String recipe, Potion input, String reagent, Potion output) {}
    private record Recipe(String id, JsonObject data, JsonObject components) {
        String type() { return data.get("type").getAsString(); }
    }

    private final Map<String, List<Recipe>> byOutput = new HashMap<>();
    private final Map<String, List<Recipe>> byType = new HashMap<>();
    private final Map<Potion, List<Brew>> brewing = new HashMap<>();
    private final JsonObject brewingDefaults;

    RecipeKnowledge(JsonObject data) {
        brewingDefaults = data.getAsJsonObject("brewingDefaults");
        for (var output : data.getAsJsonObject("recipes").entrySet()) {
            var recipes = new ArrayList<Recipe>();
            for (var entry : output.getValue().getAsJsonArray()) {
                recipes.add(index(output.getKey(), entry.getAsJsonObject()));
            }
            byOutput.put(output.getKey(), List.copyOf(recipes));
        }
        for (var entry : data.getAsJsonArray("dynamicRecipes")) index(null, entry.getAsJsonObject());
    }

    private Recipe index(String item, JsonObject row) {
        var data = row.getAsJsonObject("data");
        var type = data.get("type").getAsString();
        var recipe = new Recipe(row.get("id").getAsString(), data, resultComponents(data));
        byType.computeIfAbsent(type, ignored -> new ArrayList<>()).add(recipe);
        if (type.equals(BREWING)) {
            var input = data.getAsJsonObject("input");
            var from = new Potion(input.get("item").getAsString(), input.getAsJsonObject(POTION_COMPONENT).get("potions").getAsString());
            var to = new Potion(item, potion(recipe.components()));
            var entry = new Brew(recipe.id(), from, data.getAsJsonObject("reagent").get("item").getAsString(), to);
            brewing.computeIfAbsent(from, ignored -> new ArrayList<>()).add(entry);
        }
        return recipe;
    }

    Map<String, Object> find(String output, String type, JsonObject components, int offset) {
        var rows = output == null ? byType.getOrDefault(type, List.of()) : byOutput.getOrDefault(output, List.of());
        var matches = rows.stream().filter(recipe -> type == null || type.equals(recipe.type()))
                .filter(recipe -> matches(recipe.components(), components)).toList();
        var details = new LinkedHashMap<String, Object>();
        details.put("source", "bundled_vanilla_26.3");
        if (output != null) details.put("output", output);
        if (type != null) details.put("type", type);
        details.put("matched", matches.size());
        if (offset > matches.size()) {
            details.put("status", "RECIPE_OFFSET_OUT_OF_RANGE");
            return details;
        }
        String variant = potion(components);
        if (offset == 0 && output != null && variant != null
                && matches.stream().anyMatch(recipe -> BREWING.equals(recipe.type()))) {
            var route = waterRoute(new Potion(output, variant));
            if (!route.isEmpty()) {
                details.put("brewingDefaults", brewingDefaults);
                details.put("brewingPathFromWater", route);
            }
        }
        int size = 0, cursor = offset;
        var results = new ArrayList<Map<String, Object>>();
        for (; cursor < matches.size() && results.size() < 12; cursor++) {
            var recipe = matches.get(cursor);
            int bytes = recipe.data().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (!results.isEmpty() && size + bytes > MAX_RESULT_BYTES) break;
            results.add(Map.of("id", recipe.id(), "data", recipe.data()));
            size += bytes;
        }
        details.put("results", results);
        details.put("truncated", cursor < matches.size() || offset != 0);
        if (cursor < matches.size()) details.put("nextOffset", cursor);
        return details;
    }

    private List<Map<String, Object>> waterRoute(Potion target) {
        var water = new Potion("minecraft:potion", "minecraft:water");
        var open = new ArrayDeque<Potion>();
        var cameFrom = new HashMap<Potion, Brew>();
        cameFrom.put(water, null);
        open.add(water);
        while (!open.isEmpty() && !cameFrom.containsKey(target)) {
            for (var step : brewing.getOrDefault(open.remove(), List.of())) {
                if (!cameFrom.containsKey(step.output())) {
                    cameFrom.put(step.output(), step);
                    open.add(step.output());
                }
            }
        }
        var route = new ArrayList<Map<String, Object>>();
        for (Brew step = cameFrom.get(target); step != null; step = cameFrom.get(step.input())) {
            route.add(Map.of("recipe", step.recipe(), "input", spec(step.input()), "reagent", step.reagent(), "output", spec(step.output())));
        }
        Collections.reverse(route);
        return List.copyOf(route);
    }

    private static Map<String, Object> spec(Potion potion) {
        return Map.of("item", potion.item(), "components", Map.of(POTION_COMPONENT, Map.of("potion", potion.potion())));
    }

    private static String potion(JsonObject components) {
        if (components == null) return null;
        JsonElement element = components.get(POTION_COMPONENT);
        if (element == null) element = components.get("minecraft:" + POTION_COMPONENT);
        if (!(element instanceof JsonObject object) || !object.has("potion")) return null;
        var value = object.get("potion");
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : null;
    }

    private static JsonObject resultComponents(JsonObject recipe) {
        var result = recipe.has("result") ? recipe.get("result") : recipe.get("output");
        return result instanceof JsonObject object && object.get("components") instanceof JsonObject fields
                ? fields : new JsonObject();
    }

    static boolean matches(JsonObject actual, JsonObject expected) {
        return contains(actual, expected, true);
    }

    private static boolean contains(JsonObject actual, JsonObject expected, boolean componentKeys) {
        if (expected == null || expected.isEmpty()) return true;
        if (actual == null) return false;
        for (var field : expected.entrySet()) {
            String key = field.getKey();
            JsonElement value = actual.get(key);
            if (value == null && componentKeys) {
                if (key.startsWith("minecraft:")) value = actual.get(key.substring("minecraft:".length()));
                else if (!key.contains(":")) value = actual.get("minecraft:" + key);
            }
            if (value == null) return false;
            if (field.getValue() instanceof JsonObject nested && value instanceof JsonObject nestedActual) {
                if (!contains(nestedActual, nested, false)) return false;
            } else if (!value.equals(field.getValue())) {
                return false;
            }
        }
        return true;
    }
}
