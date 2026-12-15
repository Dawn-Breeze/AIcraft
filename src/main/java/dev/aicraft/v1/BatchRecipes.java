package dev.aicraft.v1;

import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

/** Bounded material planning against the recipes installed in this world. */
final class BatchRecipes {
    record Step(String output,int count,int runs,String recipe,List<String> inputs,boolean table) {
        boolean strip() { return recipe.isEmpty(); }
    }
    record Recipe(String id,int yield,List<List<String>> slots,boolean table) {}
    final Map<String,List<Recipe>> recipes=new HashMap<>();
    private final Map<String,Integer> stock=new HashMap<>();
    private final List<Step> plan=new ArrayList<>();
    private final Set<String> expanding=new HashSet<>();
    final ServerPlayer actor;
    private int visits;
    private String missing;
    Map<String,Integer> shortages=Map.of();

    private final Map<String,Integer> cooking=new HashMap<>();
    boolean cooks(String id){return cooking.containsKey(id);}
    int cookTicks(Step step){return cooking.getOrDefault(step.recipe(),0);}
    BatchRecipes(ServerPlayer actor){this(actor,false);}
    BatchRecipes(ServerPlayer actor,boolean processing) {
        this.actor=actor;
        var world=actor.level();
        var ctx=SlotDisplayContext.fromLevel(world);
        for (var h:world.recipeAccess().getRecipes()) {
            var r=h.value();
            boolean smelt=processing && r instanceof SmeltingRecipe;
            if (!(smelt || r instanceof ShapedRecipe || r instanceof ShapelessRecipe)
                    || r.placementInfo().isImpossibleToPlace()) continue;
            if(smelt)cooking.put(h.id().identifier().toString(),((SmeltingRecipe)r).cookingTime());
            var ingredients=r.placementInfo().ingredients();
            if (ingredients.isEmpty() || ingredients.size()>9) continue;
            boolean table=ingredients.size()>4 || r instanceof ShapedRecipe s && (s.getWidth()>2 || s.getHeight()>2);
            for (var display:r.display()) {
                var item=display.result().resolveForFirstStack(ctx);
                if (!CraftBatch.usable(item)) continue;
                var slots=ingredients.stream().map(i->i.items().map(v->v.unwrapKey().orElseThrow().identifier().toString())
                        .sorted().toList()).toList();
                recipes.computeIfAbsent(WorldAccess.item(item),k->new ArrayList<>()).add(
                        new Recipe(h.id().identifier().toString(),item.getCount(),slots,table));
            }
        }
        recipes.values().forEach(list->list.sort(Comparator.<Recipe,Boolean>comparing(r->cooking.containsKey(r.id())).thenComparing(Recipe::id)));
    }

    String missing() { return visits>8192?"BATCH_SEARCH_LIMIT":missing; }

    List<Step> plan(Map<String,Integer> initial,Map<String,Integer> targets) {
        stock.clear();
        stock.putAll(initial);
        plan.clear();
        shortages=Map.of();visits=0;
        missing=null;
        // Reserving each final product here prevents spending it twice as an ingredient.
        for (var entry:targets.entrySet()) {
            if (!consume(entry.getKey(),entry.getValue())) {
                // A failed path (e.g. a dye conversion) is not a required material.
                var demand=new ResourcePlanner(this).requirements(initial,targets);
                shortages=demand.required();
                missing=shortages.isEmpty()?entry.getKey():shortages.keySet().iterator().next();
                return List.of();
            }
        }
        missing=null;
        var combined=new ArrayList<Step>();
        for (var step:plan) {
            if (!combined.isEmpty()) {
                var prior=combined.getLast();
                if (prior.output().equals(step.output()) && prior.recipe().equals(step.recipe())
                        && prior.inputs().equals(step.inputs()) && prior.count()+step.count()<=65536) {
                    combined.set(combined.size()-1,new Step(step.output(),prior.count()+step.count(),
                            prior.runs()+step.runs(),step.recipe(),step.inputs(),step.table()));
                    continue;
                }
            }
            combined.add(step);
        }
        return combined;
    }

    private boolean consume(String item,int count) {
        if (++visits>8192 || plan.size()>=512 || expanding.size()>12) {
            missing="BATCH_SEARCH_LIMIT";
            return false;
        }
        int have=stock.getOrDefault(item,0);
        if (have>=count) {
            stock.put(item,have-count);
            return true;
        }
        if (!expanding.add(item)) return false;
        int need=count-have;
        var saved=new HashMap<>(stock);
        int mark=plan.size();
        String priorMissing=missing;
        boolean cycleOnly=false;
        try {
            stock.put(item,0);
            if (item.matches("minecraft:stripped_[a-z_]+_(log|stem)")) {
                String raw=item.replace("minecraft:stripped_","minecraft:");
                if (consume(raw,need)) {
                    missing=priorMissing;
                    plan.add(new Step(item,need,need,"",List.of(raw),false));
                    return true;
                }
            }
            for (var r:recipes.getOrDefault(item,List.of())) {
                if (visits>8192) break;
                restore(saved,mark);
                missing=priorMissing;
                stock.put(item,0);
                int runs=Math.ceilDiv(need,r.yield());
                var inputs=new ArrayList<String>();
                for (var options:r.slots()) {
                    String chosen=null;
                    var choices=new ArrayList<>(options);
                    choices.sort(Comparator.comparingInt((String s)->rank(s,item,runs)).thenComparing(String::compareTo));
                    for (String input:choices) {
                        if (expanding.contains(input)) { cycleOnly=true; continue; }
                        missing=priorMissing;
                        if (consume(input,runs)) { chosen=input; break; }
                        if (visits>8192) break;
                    }
                    if (chosen==null) break;
                    inputs.add(chosen);
                }
                if (inputs.size()==r.slots().size()) {
                    missing=priorMissing;
                    stock.put(item,runs*r.yield()-need);
                    plan.add(new Step(item,runs*r.yield(),runs,r.id(),List.copyOf(inputs),r.table()));
                    return true;
                }
            }
            missing=priorMissing;
            if (missing==null && !cycleOnly) missing=item;
            restore(saved,mark);
            return false;
        } finally { expanding.remove(item); }
    }

    private int rank(String s,String output,int n) {
        int score=stock.getOrDefault(s,0)>=n?0:100;
        if (s.endsWith("_planks")) {
            String base=s.substring(0,s.length()-7);
            if (stock.getOrDefault(base+"_log",0)>0 || stock.getOrDefault(base+"_stem",0)>0) score-=20;
        }
        if (output.endsWith("_planks") && !(s.endsWith("_log") || s.endsWith("_stem"))) score+=5;
        if (s.contains(":stripped_")) score+=10;
        return score;
    }

    private void restore(Map<String,Integer> saved,int mark) {
        stock.clear();
        stock.putAll(saved);
        plan.subList(mark,plan.size()).clear();
    }
}
