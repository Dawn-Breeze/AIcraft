package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.entity.Entity;

final class Warehouse {
    static final String[] ROLES={"取货","满盒取货","手动散货","自动换盒","只读库存","存入","运行补充","投料","成品","空盒供应","机器人补给","装盒输出"};
    static final String[] TYPES={"生产","加工","存储","复杂配方合成站","树场","大型熔炉组","全物品","大宗存储","多物品存储","自定义"};
    static final String[] MODES={"开关控制","独立启停","一键启动","自动运行","脚本控制","Carpet 假人","机器人操作","玩家操作"};
    static class Zone {
        String name="",role="取货",dimension="",a="",b="",item="",method="容器",stand="",look="",accept="全部",mode="";
        int wait=180,floor=0,minimum=0,target=0,priority=0;
        Map<String,String> mapping=new TreeMap<>();
        boolean source(){return Set.of("取货","成品","满盒取货","手动散货","自动换盒","装盒输出").contains(role);}
        boolean bulk(){return role.equals("满盒取货")||role.equals("装盒输出");}
        boolean supports(String id){return item.isBlank()||Arrays.asList(item.split("[,，\\s]+")).contains(id);}
        boolean accepts(ItemStack stack){
            var box=BoxedItems.contents(stack);
            if(!supports(box==null?WorldAccess.item(stack):box.item()))return false;
            int f=BoxedItems.form(stack);
            return switch(accept){
                case "全部"->true;
                case "仅标准满盒"->f==2||f==3;
                case "除标准满盒"->f!=2&&f!=3;
                default->Arrays.asList(accept.split("[,，\\s]+")).contains(BoxedItems.FORMS[f]);
            };
        }
        BlockPos min(){var x=pos(a);var y=pos(b);return new BlockPos(Math.min(x.getX(),y.getX()),Math.min(x.getY(),y.getY()),Math.min(x.getZ(),y.getZ()));}
        BlockPos max(){var x=pos(a);var y=pos(b);return new BlockPos(Math.max(x.getX(),y.getX()),Math.max(x.getY(),y.getY()),Math.max(x.getZ(),y.getZ()));}
        transient BlockPos low,high;
        boolean has(BlockPos p){
            if(low==null){low=min();high=max();}
            return inside(p,low,high);
        }
        void validate(net.minecraft.server.MinecraftServer server){
            var level=MachineFiles.level(server,dimension);
            if(level==null||name.isBlank()||!List.of(ROLES).contains(role))throw new IllegalArgumentException("请检查区域名称、用途和维度");
            var x=min();var y=max();
            if(!level.getWorldBorder().isWithinBounds(x)||!level.getWorldBorder().isWithinBounds(y)||level.isOutsideBuildHeight(x)||level.isOutsideBuildHeight(y)
                    ||((long)(y.getX()>>4)-(x.getX()>>4)+1)*((y.getZ()>>4)-(x.getZ()>>4)+1)>256)
                throw new IllegalArgumentException("选区超界或覆盖超过 256 区块");
            if(wait<0||wait>3600||priority<0||floor<0||minimum<0||target<0)throw new IllegalArgumentException("请检查等待秒数和库存阈值");
            if(!method.equals("容器")){pos(stand);pos(look);}
            if(!item.isBlank())item=String.join(" ",Arrays.stream(item.split("[,，\\s]+")).map(ProjectDesk::itemId).toList());
            if(role.equals("运行补充")&&item.isBlank())throw new IllegalArgumentException("请指定消耗品");
            if(role.equals("运行补充")&&target>0&&target<minimum)throw new IllegalArgumentException("补至数量不能低于最低数量");
        }
    }
    static class Plan {
        String name="",product="",on="",off="",control="独立启停",destination="",notes="",run="";
    }
    static List<Zone> zones(JsonObject m){
        if(m==null)return List.of();
        var out=new ArrayList<Zone>();
        if(m.has("zones"))Collections.addAll(out,AICraft.JSON.fromJson(m.get("zones"),Zone[].class));
        return out;
    }
    static List<Plan> plans(JsonObject m){
        var out=new ArrayList<Plan>();
        if(m.has("plans"))Collections.addAll(out,AICraft.JSON.fromJson(m.get("plans"),Plan[].class));
        return out;
    }
    static String get(JsonObject o,String k,String def){return o!=null&&o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():def;}
    static String control(JsonObject m){return get(m,"control","独立启停");}
    static BlockPos pos(String s){
        var v=s.strip().split("[,，\\s]+");
        if(v.length!=3)throw new IllegalArgumentException("请填写三个整数坐标");
        return new BlockPos(Integer.parseInt(v[0]),Integer.parseInt(v[1]),Integer.parseInt(v[2]));
    }
    static boolean inside(BlockPos p,BlockPos a,BlockPos b){return p.getX()>=a.getX()&&p.getX()<=b.getX()&&p.getY()>=a.getY()&&p.getY()<=b.getY()&&p.getZ()>=a.getZ()&&p.getZ()<=b.getZ();}
    static String xyz(BlockPos p){return p.toShortString().replace(",","");}
    static java.lang.reflect.Field tis;
    static {
        try{tis=Class.forName("carpettisaddition.CarpetTISAdditionSettings",false,Warehouse.class.getClassLoader()).getField("largeBarrel");}
        catch(ReflectiveOperationException|LinkageError ignored){}
    }
    static BlockPos partner(ServerLevel level,BlockPos p){
        if(tis==null||level==null)return null;
        var state=WorldAccess.state(level,p);
        if(state==null||!state.is(Blocks.BARREL))return null;
        try{if(!tis.getBoolean(null))return null;}catch(IllegalAccessException|LinkageError ex){return null;}
        var d=state.getValue(BarrelBlock.FACING).getOpposite();
        var q=p.relative(d);var other=WorldAccess.state(level,q);
        return other!=null&&other.is(Blocks.BARREL)&&other.getValue(BarrelBlock.FACING)==d?q:null;
    }
    static boolean safe(Object be){
        return be instanceof Container&&!(be instanceof BaseContainerBlockEntity b&&b.isLocked())
            &&!(be instanceof RandomizableContainerBlockEntity r&&r.getLootTable()!=null)
            &&!(be instanceof net.minecraft.world.entity.vehicle.ContainerEntity v&&v.getContainerLootTable()!=null);
    }
    record Bin(BlockPos p,Container c,String key){}
    static List<Bin> scan(ServerLevel level,Zone z,boolean require){
        var out=new ArrayList<Bin>();var seen=new HashSet<BlockPos>();var a=z.min();var b=z.max();
        if(level==null)throw new IllegalArgumentException("维度不可用");
        for(int x=a.getX()>>4;x<=b.getX()>>4;x++)for(int k=a.getZ()>>4;k<=b.getZ()>>4;k++){
            var chunk=level.getChunkSource().getChunkNow(x,k);
            if(chunk==null){if(require)throw new IllegalArgumentException("区域未完整加载 "+z.name);continue;}
            for(var entry:chunk.getBlockEntities().entrySet()){
                var p=entry.getKey();
                if(!inside(p,a,b)||seen.contains(p)||!(entry.getValue() instanceof Container))continue;
                var parts=SupplyScope.parts(level,p);
                if(parts.stream().anyMatch(q->!inside(q,a,b)||!safe(level.getBlockEntity(q)))){
                    if(require)throw new IllegalArgumentException("容器跨界、上锁或不可读 "+xyz(p));continue;
                }
                seen.addAll(parts);
                var first=Collections.min(parts);
                var c=ProjectStock.at(level,first);
                if(c==null&&parts.size()==1)c=(Container)entry.getValue();
                if(c!=null)out.add(new Bin(first,c,xyz(first)));
                else if(require)throw new IllegalArgumentException("无法打开 "+xyz(p));
            }
        }
        for(var e:level.getEntities((Entity)null,new AABB(a.getX(),a.getY(),a.getZ(),b.getX()+1,b.getY()+1,b.getZ()+1),v->v instanceof Container))
            if(inside(e.blockPosition(),a,b)&&safe(e))out.add(new Bin(e.blockPosition().immutable(),(Container)e,e.getUUID().toString()));
        out.sort(Comparator.comparing(Bin::p).thenComparing(Bin::key));return out;
    }
    static Map<String,String> classify(ServerLevel level,Zone zone){
        var map=new TreeMap<String,String>();var bad=new ArrayList<String>();
        for(var bin:scan(level,zone,true)){
            String key="";
            for(int i=0;i<bin.c().getContainerSize();i++){
                var s=bin.c().getItem(i);
                if(s.isEmpty())continue;
                if(!CraftBatch.usable(s)||BoxedItems.shulker(s)||!key.isEmpty()&&!key.equals(WorldAccess.item(s))){bad.add(bin.key());break;}
                key=WorldAccess.item(s);
            }
            if(!key.isEmpty())map.put(bin.key(),key);
        }
        if(!bad.isEmpty())throw new IllegalArgumentException("杂箱或特殊组件，保留旧映射 "+bad);
        return map;
    }
}
