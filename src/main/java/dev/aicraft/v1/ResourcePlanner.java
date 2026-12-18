package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;

/** Bounded dry run. Each competing recipe has its own stock, deficits and surplus.
 * The exact vanilla recipe and inventory are still checked again before crafting. */
final class ResourcePlanner {
    record Demand(Map<String,Integer> required,List<String> recipes,boolean table,boolean furnace){}
    private final BatchRecipes book;
    private final Set<String> stack=new HashSet<>();
    private final Set<String> local=new HashSet<>();
    private int nodes;
    private boolean sampled;
    ResourcePlanner(BatchRecipes book){this.book=book;}
    private static final class Branch {
        Map<String,Integer> stock;
        LinkedHashMap<String,Integer> need=new LinkedHashMap<>();
        List<String> recipes=new ArrayList<>();
        boolean table,furnace;
        long cost;
        Branch(Map<String,Integer> initial){stock=new HashMap<>(initial);}
        Branch copy(){
            var b=new Branch(stock);b.need.putAll(need);b.cost=cost;b.table=table;b.furnace=furnace;
            b.recipes.addAll(recipes);return b;
        }
    }
    static boolean harvestable(String id){
        String source=ResourceGoal.source(id);
        var block=BuiltInRegistries.BLOCK.getValue(Identifier.parse(source));
        if(block==null||block==Blocks.AIR||block.defaultBlockState().hasBlockEntity())return false;
        var state=block.defaultBlockState();
        return !source.equals(id)||state.is(BlockTags.LOGS)||state.is(BlockTags.SAND)
                ||block==Blocks.OBSIDIAN||block==Blocks.DIRT||block==Blocks.GRAVEL||block==Blocks.NETHERRACK;
    }
    private void observe(){
        var actor=book.actor;var level=actor.level();
        for(var p:BlockPos.betweenClosed(actor.blockPosition().offset(-10,-3,-10),actor.blockPosition().offset(10,6,10))){
            var state=WorldAccess.state(level,p);
            if(state!=null&&state.is(BlockTags.LOGS))local.add(WorldAccess.id(state));
        }
    }
    Demand requirements(Map<String,Integer> initial,Map<String,Integer> targets){
        if(!sampled){observe();sampled=true;}
        nodes=0;
        var b=new Branch(initial);
        // Reserve already satisfied targets, independently of map iteration order.
        var open=new LinkedHashMap<String,Integer>();
        for(var e:targets.entrySet()){
            int n=Math.min(e.getValue(),b.stock.getOrDefault(e.getKey(),0));
            b.stock.merge(e.getKey(),-n,Integer::sum);
            if(n<e.getValue())open.put(e.getKey(),e.getValue()-n);
        }
        for(var e:open.entrySet()){
            var next=expand(b,e.getKey(),e.getValue());
            if(next==null){b.need.merge(e.getKey(),e.getValue(),Integer::sum);continue;}
            b=next;
        }
        return new Demand(Collections.unmodifiableMap(b.need),List.copyOf(b.recipes),b.table,b.furnace);
    }
    private int rank(Branch b,String item){
        if(b.stock.getOrDefault(item,0)>0)return 0;
        if(local.contains(item))return 1;
        for(var r:book.recipes.getOrDefault(item,List.of()))
            if(r.slots().size()==1 && r.slots().getFirst().stream().anyMatch(x->local.contains(x)||b.stock.getOrDefault(x,0)>0))return 2;
        return 3;
    }
    private Branch expand(Branch base,String item,int count){
        if(stack.contains(item)||stack.size()>=10||++nodes>4096)return null;
        var b=base.copy();
        int have=Math.min(count,b.stock.getOrDefault(item,0));
        b.stock.merge(item,-have,Integer::sum);
        int n=count-have;
        if(n==0)return b;
        boolean natural=harvestable(item);
        boolean interaction=!UseSources.forItem(item).isEmpty();
        var variants=book.recipes.getOrDefault(item,List.of());
        Branch best=null;
        if(natural||interaction||variants.isEmpty()){
            best=b.copy();best.need.merge(item,n,Integer::sum);
            best.cost+=(natural?(local.contains(item)?4L:12L):interaction?24L:1000L)*n;
            if(natural)return best;
        }
        stack.add(item);
        try {
            var order=new ArrayList<>(variants);
            order.sort(Comparator.comparingInt(r->r.slots().stream().mapToInt(List::size).max().orElse(0)));
            for(var r:order){
                if(nodes>=4096)break;
                int runs=Math.ceilDiv(n,r.yield());
                var path=b.copy();path.cost+=runs;
                for(var slot:r.slots()){
                    var choices=new ArrayList<>(slot);
                    final var current=path;
                    choices.sort(Comparator.comparingInt(id->rank(current,id)));
                    Branch chosen=null;
                    for(String id:choices){
                        if(nodes>=4096)break;
                        var option=expand(path,id,runs);
                        if(option!=null && (chosen==null||option.cost<chosen.cost))chosen=option;
                        if(chosen!=null&&chosen.cost==path.cost)break;
                    }
                    if(chosen==null || best!=null && chosen.cost>=best.cost){path=null;break;}
                    path=chosen;
                }
                if(path==null)continue;
                path.stock.merge(item,runs*r.yield()-n,Integer::sum);
                path.recipes.add(r.id());path.table|=r.table();
                path.furnace|=book.cooks(r.id());
                if(best==null||path.cost<best.cost)best=path;
            }
        }finally{stack.remove(item);}
        // If no known way to derive this material exists, report the direct ingredient.
        if(best==null||best.cost-b.cost>=1000L*n && !stack.isEmpty()){
            b.need.merge(item,n,Integer::sum);b.cost+=1000L*n;return b;
        }
        return best;
    }
}
