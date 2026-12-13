package dev.aicraft.v1;

import com.google.gson.*;
import it.unimi.dsi.fastutil.longs.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** One immutable placement. Packed order is Y, chunk Z, chunk X, local Z, local X. */
final class PrintBlueprint {
    record Transform(int x,int y,int z,String rotation,String mirror,boolean enabled) {
        BlockPos origin(){return new BlockPos(x,y,z);}
        Rotation rot(){return Rotation.valueOf(rotation);}
        Mirror flip(){return Mirror.valueOf(mirror);}
        BlockPos apply(BlockPos p){
            int x=p.getX(), y=p.getY(), z=p.getZ();
            if(flip()==Mirror.FRONT_BACK)x=-x;
            if(flip()==Mirror.LEFT_RIGHT)z=-z;
            return switch(rot()){
                case NONE -> new BlockPos(x,y,z);
                case CLOCKWISE_90 -> new BlockPos(-z,y,x);
                case CLOCKWISE_180 -> new BlockPos(-x,y,-z);
                case COUNTERCLOCKWISE_90 -> new BlockPos(z,y,-x);
            };
        }
    }
    record Spec(String file,String dimension,Transform main,Map<String,Transform> regions,String only) {}
    record Fill(Map<Integer,ItemStack> slots,Set<Integer> disabled) {}
    record Cell(BlockState state,ItemStack item,int units,boolean sensitive,boolean manual) {}
    final Long2IntOpenHashMap cells=new Long2IntOpenHashMap();
    final Map<Long,Fill> fills=new HashMap<>();
    final List<Cell> palette=new ArrayList<>();
    final Map<BlockState,Integer> ids=new IdentityHashMap<>();
    final Map<Item,String> simpleKeys=new IdentityHashMap<>();
    final List<String> regions=new ArrayList<>(), notes=new ArrayList<>();
    final Map<String,ItemStack> materials=new TreeMap<>();
    final Map<String,Integer> full=new TreeMap<>(), stuffing=new TreeMap<>();
    long[] order;
    int unknownInventories;
    final Spec spec;
    PrintBlueprint(Spec spec){this.spec=spec;cells.defaultReturnValue(-1);}
    static long key(BlockPos p) {
        int x=p.getX()+33554432,z=p.getZ()+33554432;
        if(x<0||x>=67108864||z<0||z>=67108864||p.getY() < -2048||p.getY()>2047)
            throw new IllegalArgumentException("投影超出坐标范围");
        return ((long)p.getY()<<52)|((long)(z>>4)<<30)|((long)(x>>4)<<8)|((z&15)<<4)|(x&15);
    }
    static BlockPos pos(long k){
        return new BlockPos((int)((k>>>8)&4194303)*16+(int)(k&15)-33554432,(int)(k>>52),
                (int)((k>>>30)&4194303)*16+(int)((k>>>4)&15)-33554432);
    }
    Cell cell(long k){int i=cells.get(k);return i<0?null:palette.get(i);}
    static String id(ItemStack s){return WorldAccess.item(s);}
    String material(ItemStack stack) {
        String base=id(stack);
        boolean simple=ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance());
        String name=simple?base:base+"#1";
        if(ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance())&&simpleKeys.containsKey(stack.getItem()))
            return simpleKeys.get(stack.getItem());
        for(int i=simple?1:2;materials.containsKey(name);i++){
            if(ItemStack.isSameItemSameComponents(materials.get(name),stack))return name;
            name=base+"#"+i;
        }
        materials.put(name,stack.copyWithCount(1));
        if(ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance()))simpleKeys.put(stack.getItem(),name);
        return name;
    }
    private static final Set<String> DANGEROUS=Set.of("command_block","chain_command_block","repeating_command_block",
            "jigsaw","moving_piston","piston_head","nether_portal","end_gateway","spawner","trial_spawner","vault");
    static final Set<String> PROTECTED=Set.of("bedrock","end_portal","end_portal_frame","light","barrier","structure_block");
    static String shortId(String id){return id.startsWith("minecraft:")?id.substring(10):id;}
    static String prop(BlockState s,String k){return WorldAccess.properties(s).getOrDefault(k,"");}
    private static Cell describe(BlockState s){
        String block=shortId(WorldAccess.id(s));
        Item item=s.getBlock().asItem();
        if(s.is(Blocks.REDSTONE_WIRE))item=Items.REDSTONE;
        if(s.is(Blocks.TRIPWIRE))item=Items.STRING;
        if(s.is(Blocks.WALL_TORCH))item=Items.TORCH;
        if(s.is(Blocks.REDSTONE_WALL_TORCH))item=Items.REDSTONE_TORCH;
        if(s.is(Blocks.SOUL_WALL_TORCH))item=Items.SOUL_TORCH;
        int units=1;
        if("upper".equals(prop(s,"half"))||"head".equals(prop(s,"part")))units=0;
        if("double".equals(prop(s,"type")))units=2;
        for(String k:List.of("layers","candles","pickles","eggs","flower_amount","segment_amount")){
            String v=prop(s,k);if(!v.isEmpty())units=Integer.parseInt(v);
        }
        boolean sensitive=Set.of("observer","redstone_block","tnt","redstone_torch","redstone_wall_torch","daylight_detector").contains(block)
                ||"true".equals(prop(s,"extended"))||"true".equals(prop(s,"triggered"));
        boolean manual=DANGEROUS.contains(block)||item==Items.AIR||block.startsWith("potted_")||
                "true".equals(prop(s,"waterlogged"))||"true".equals(prop(s,"extended"))
                ||s.is(Blocks.WATER)||s.is(Blocks.LAVA);
        return new Cell(s,new ItemStack(item),units,sensitive,manual);
    }
    private static BlockPos xyz(CompoundTag c){
        int[] a=c.getIntArray("Pos").orElse(null);
        if(a!=null&&a.length==3)return new BlockPos(a[0],a[1],a[2]);
        if(!c.contains("x")||!c.contains("y")||!c.contains("z"))throw new IllegalArgumentException("缺少区域坐标");
        return new BlockPos(c.getIntOr("x",0),c.getIntOr("y",0),c.getIntOr("z",0));
    }
    private static <T extends Comparable<T>> BlockState with(BlockState s,Property<T> p,String value){
        return s.setValue(p,p.getValue(value).orElseThrow(()->new IllegalArgumentException("未知属性值 "+p.getName()+"="+value)));
    }
    private static BlockState decode(CompoundTag tag){
        String name=tag.getStringOr("Name",tag.getStringOr("name",""));
        Identifier id=Identifier.parse(name);
        if(!BuiltInRegistries.BLOCK.containsKey(id))throw new IllegalArgumentException("未注册的方块 "+name);
        var s=BuiltInRegistries.BLOCK.getValue(id).defaultBlockState();
        var props=tag.getCompoundOrEmpty(tag.contains("Properties")?"Properties":"properties");
        for(String k:props.keySet()){
            var p=s.getBlock().getStateDefinition().getProperty(k);
            if(p==null)throw new IllegalArgumentException("不兼容的方块属性 "+name+"."+k);
            s=with(s,p,props.getStringOr(k,""));
        }
        return s;
    }
    private static int offset(int n){return n<0?n+1:0;}
    static PrintBlueprint read(Path file,Spec spec,HolderLookup.Provider registry) throws IOException{
        var plan=new PrintBlueprint(spec);
        var root=NbtIo.readCompressed(file,NbtAccounter.create(512L<<20));
        var regions=root.getCompoundOrEmpty("Regions");
        var main=spec.main();
        long volume=0;
        for(String name:new TreeSet<>(regions.keySet())){
            if(!spec.only().isBlank()&&!name.equals(spec.only()))continue;
            var region=regions.getCompoundOrEmpty(name);
            var origin=xyz(region.getCompoundOrEmpty("Position"));
            var sub=spec.regions().getOrDefault(name,new Transform(origin.getX(),origin.getY(),origin.getZ(),"NONE","NONE",true));
            if(!sub.enabled())continue;
            plan.regions.add(name);
            var size=xyz(region.getCompoundOrEmpty("Size"));
            int w=Math.abs(size.getX()),h=Math.abs(size.getY()),d=Math.abs(size.getZ());
            if(w<1||h<1||d<1||w>60000000||d>60000000||h>4096||(volume+=(long)w*h*d)>128_000_000)
                throw new IllegalArgumentException("区域体积超限 "+name);
            var start=main.origin().offset(main.apply(sub.origin()));
            var min=new BlockPos(offset(size.getX()),offset(size.getY()),offset(size.getZ()));
            var entries=region.getListOrEmpty("BlockStatePalette");
            int[] ids=new int[entries.size()];
            for(int i=0;i<ids.length;i++){
                var s=decode((CompoundTag)entries.get(i)).mirror(main.flip());
                Mirror mirror=sub.flip();
                if(mirror!=Mirror.NONE&&(main.rot()==Rotation.CLOCKWISE_90||main.rot()==Rotation.COUNTERCLOCKWISE_90))
                    mirror=mirror==Mirror.LEFT_RIGHT?Mirror.FRONT_BACK:Mirror.LEFT_RIGHT;
                s=s.mirror(mirror).rotate(main.rot().getRotated(sub.rot()));
                if(s.isAir()||s.is(Blocks.STRUCTURE_VOID)){ids[i]=-1;continue;}
                ids[i]=plan.ids.computeIfAbsent(s,k->{plan.palette.add(describe(k));return plan.palette.size()-1;});
            }
            int bits=Math.max(2,32-Integer.numberOfLeadingZeros(ids.length-1));
            long mask=(1L<<bits)-1;
            long[] data=region.getLongArray("BlockStates").orElseThrow();
            if(ids.length==0||data.length*64L<(long)w*h*d*bits)throw new IOException("区域数据不完整 "+name);
            String[] materialKeys=new String[plan.palette.size()];
            for(int code:ids)if(code>=0){
                var cell=plan.palette.get(code);
                if(cell.units()>0&&!cell.item().isEmpty())materialKeys[code]=plan.material(cell.item());
            }
            long heapLimit=Runtime.getRuntime().maxMemory()/96;
            for(int i=0;i<w*h*d;i++){
                long bit=(long)i*bits;
                int j=(int)(bit>>>6),shift=(int)(bit&63);
                long value=data[j]>>>shift;
                if(shift+bits>64)value|=data[j+1]<<(64-shift);
                int code=ids[(int)(value&mask)];
                if(code<0)continue;
                var local=min.offset(i%w,i/(w*d),i/w%d);
                var p=start.offset(sub.apply(main.apply(local)));
                long k=key(p);
                if(plan.cells.size()>heapLimit)throw new IOException("投影超过当前堆内存预算，请按子区导入");
                int old=plan.cells.putIfAbsent(k,code);
                if(old>=0&&old!=code)throw new IllegalArgumentException("子区重叠冲突 "+p.toShortString());
                if(old>=0)continue;
                var c=plan.palette.get(code);
                if(materialKeys[code]!=null)plan.full.merge(materialKeys[code],c.units(),Integer::sum);
            }
            for(var e:region.getListOrEmpty("TileEntities")){
                var tag=(CompoundTag)e;
                var p=start.offset(sub.apply(main.apply(min.offset(xyz(tag)))));
                long k=key(p);
                if(!plan.cells.containsKey(k))continue;
                if(!tag.contains("Items")&&!tag.contains("items")&&!tag.contains("disabled_slots"))continue;
                Map<Integer,ItemStack> slots=new TreeMap<>();
                Set<Integer> off=new TreeSet<>();
                for(int n:tag.getIntArray("disabled_slots").orElse(new int[0]))off.add(n);
                for(var raw:tag.getListOrEmpty(tag.contains("Items")?"Items":"items")){
                    var t=(CompoundTag)raw;
                    int slot=t.getIntOr("Slot",t.getIntOr("slot",-1));
                    var payload=t.getCompound("item").orElse(t).copy();
                    if(payload.contains("Count")&&!payload.contains("count")){
                        if(payload.contains("tag"))throw new IOException("旧版物品组件需转换后再导入 "+p.toShortString());
                        payload.putInt("count",payload.getIntOr("Count",1));
                    }
                    var item=ItemStack.CODEC.parse(registry.createSerializationContext(NbtOps.INSTANCE),payload).getOrThrow();
                    if(slot<0||item.isEmpty()||item.getCount()>item.getMaxStackSize()||slots.put(slot,item)!=null)
                        throw new IOException("容器槽位异常 "+p.toShortString());
                }
                if(plan.fills.putIfAbsent(k,new Fill(slots,off))!=null)throw new IOException("重复容器 "+p.toShortString());
                slots.values().forEach(s->plan.stuffing.merge(plan.material(s),s.getCount(),Integer::sum));
            }
            if(!region.getListOrEmpty("Entities").isEmpty())plan.notes.add(name+" 有实体，请人工核对实体及其库存");
        }
        plan.order=plan.cells.keySet().toLongArray();
        if(plan.order.length==0)throw new IOException("所选范围没有可读取的投影方块");
        plan.materials.keySet().removeIf(k->!plan.full.containsKey(k)&&!plan.stuffing.containsKey(k));
        Arrays.sort(plan.order);
        for(long k:plan.order)if(plan.cell(k).state().hasBlockEntity()&&!plan.fills.containsKey(k)
                &&plan.cell(k).state().getBlock() instanceof BaseEntityBlock)plan.unknownInventories++;
        return plan;
    }
}
