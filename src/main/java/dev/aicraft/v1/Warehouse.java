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
    static final String[] ROLES={"取货","满盒取货","手动散货","自动换盒","只读库存","存入","运行补充","投料","成品","空盒供应","机器人补给","装盒输出","保护范围"};
    static final String[] TYPES={"生产","加工","存储","复杂配方合成站","树场","大型熔炉组","全物品","大宗存储","多物品存储","自定义"};
    static final String[] MODES={"开关控制","独立启停","一键启动","自动运行","脚本控制","Carpet 假人","机器人操作","玩家操作"};
    static class Zone {
        String name="",role="取货",dimension="",a="",b="",item="",method="容器",stand="",look="",accept="全部",mode="",sources="",button="",after="",entityType="";
        int wait=180,floor=0,minimum=0,target=0,priority=0;
        Map<String,String> mapping=new TreeMap<>();
        boolean triggers(){return !button.isBlank()||!after.isBlank();}
        String dispatchSteps(){return after.isBlank()&&!button.isBlank()?"button "+button:after;}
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
            if(!role.equals("存入")||!Set.of("容器","实体容器").contains(method))button="";
            if(!method.equals("实体容器"))entityType="";
            if(!role.equals("存入"))after="";
            if(!after.isBlank()){
                MachineRuntime.script(after);
                button="";
            }
            if(!button.isBlank())pos(button);
            if(method.equals("实体容器")&&entityType.isBlank())throw new IllegalArgumentException("请指定实体类型，例如 minecraft:chest_minecart");
            if(!Set.of("容器","实体容器").contains(method)){pos(stand);pos(look);}
            if(!item.isBlank())item=String.join(" ",Arrays.stream(item.split("[,，\\s]+")).map(ProjectDesk::itemId).toList());
            if(role.equals("运行补充")&&item.isBlank())throw new IllegalArgumentException("请指定消耗品");
            if(role.equals("运行补充")&&target>0&&target<minimum)throw new IllegalArgumentException("补至数量不能低于最低数量");
        }
    }
    static class Plan {
        String outcome="运行",slot="chest";
        int threshold=1,waitSeconds=300;
        void validateOutcome(){
            if(!Set.of("运行","背包数量","经验等级","饱食度","装备耐久").contains(outcome)
                    ||threshold<1||waitSeconds<1||waitSeconds>7200
                    ||outcome.equals("背包数量")&&product.isBlank()
                    ||outcome.equals("饱食度")&&threshold>20
                    ||outcome.equals("装备耐久")&&(threshold>100||Arrays.stream(net.minecraft.world.entity.EquipmentSlot.values())
                        .noneMatch(s->s.getName().equals(slot))))
                throw new IllegalArgumentException("请核对完成条件、目标值、物品与超时（1–7200 秒）");
        }
        int observed(net.minecraft.server.level.ServerPlayer player){
            return switch(outcome){
                case "背包数量" -> ProjectStock.loose(player.getInventory(),AssemblyStation.stack(product));
                case "经验等级" -> player.experienceLevel;
                case "饱食度" -> player.getFoodData().getFoodLevel();
                case "装备耐久" -> {
                    var eq=Arrays.stream(net.minecraft.world.entity.EquipmentSlot.values()).filter(s->s.getName().equals(slot)).findFirst().orElseThrow();
                    var stack=player.getItemBySlot(eq);
                    yield stack.isDamageableItem() && (product.isEmpty()||WorldAccess.item(stack).equals(product))
                            ? (int)(100L*(stack.getMaxDamage()-stack.getDamageValue())/stack.getMaxDamage()):-1;
                }
                default -> 1;
            };
        }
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
    static boolean storage(JsonObject m){return get(m,"category","").equals("存储")||Set.of("存储","全物品","大宗存储","多物品存储","普通仓库").contains(get(m,"template",""));}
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
    // CompoundContainer wrappers are rebuilt on every scan. Pin the actual halves.
    record BinBinding(String key,BlockPos pos,List<?> parts){
        static BinBinding capture(ServerLevel world,Bin bin){
            return new BinBinding(bin.key(),bin.p(),bin.c() instanceof Entity entity?List.of(entity)
                    :SupplyScope.parts(world,bin.p()).stream().map(world::getBlockEntity).toList());
        }
        boolean present(ServerLevel world,List<Bin> bins){
            return bins.stream().anyMatch(bin->key.equals(bin.key())&&equals(capture(world,bin)));
        }
    }
    static boolean fullyLoaded(ServerLevel world,Zone zone){
        var a=zone.min();var b=zone.max();
        for(int x=a.getX()>>4;x<=b.getX()>>4;x++)for(int z=a.getZ()>>4;z<=b.getZ()>>4;z++)
            if(world.getChunkSource().getChunkNow(x,z)==null)return false;
        return true;
    }
    static List<Bin> scan(ServerLevel level,Zone z,boolean require){
        return scan(level,z,require,false);
    }
    // Only the owner's explicit classification request can read a draft. Never publish draft access.
    static List<Bin> stationDraft(ServerLevel level,Zone z){return scan(level,z,true,true);}
    private static List<Bin> scan(ServerLevel level,Zone z,boolean require,boolean draft){
        var out=new ArrayList<Bin>();var seen=new HashSet<BlockPos>();var a=z.min();var b=z.max();
        if(level==null)throw new IllegalArgumentException("维度不可用");
        for(int x=a.getX()>>4;x<=b.getX()>>4;x++)for(int k=a.getZ()>>4;k<=b.getZ()>>4;k++){
            var chunk=level.getChunkSource().getChunkNow(x,k);
            if(chunk==null){if(require)throw new IllegalArgumentException("区域未完整加载 "+z.name);continue;}
            for(var entry:chunk.getBlockEntities().entrySet()){
                var p=entry.getKey();
                if(z.method.equals("实体容器")||!inside(p,a,b)||seen.contains(p)||!(entry.getValue() instanceof Container))continue;
                var parts=SupplyScope.parts(level,p);
                String error="";
                for(var q:parts){
                    if(!inside(q,a,b)){error="双容器另一半在选区外 "+xyz(q);break;}
                    if(!level.isLoaded(q)){error="区块未加载 "+xyz(q);break;}
                    if(!safe(level.getBlockEntity(q))){error="容器上锁、未生成战利品或不可读 "+xyz(q);break;}
                    if(!draft&&!MachineAccess.point(level,q,"read")){error="此位置未登记读取权限 "+xyz(q);break;}
                }
                if(error.isEmpty()&&parts.size()==2&&!SupplyScope.parts(level,parts.get(1)).contains(p))error="双容器连接已变化";
                if(!error.isEmpty()){
                    if(require)throw new IllegalArgumentException(xyz(p)+" · "+error);
                    continue;
                }
                seen.addAll(parts);
                var first=Collections.min(parts);
                Container c=(Container)level.getBlockEntity(first);
                if(parts.size()==2)c=new CompoundContainer(c,(Container)level.getBlockEntity(Collections.max(parts)));
                out.add(new Bin(first,c,xyz(first)));
            }
        }
        if(z.method.equals("实体容器"))for(var e:level.getEntities((Entity)null,new AABB(a.getX(),a.getY(),a.getZ(),b.getX()+1,b.getY()+1,b.getZ()+1),v->v instanceof Container))
            if(inside(e.blockPosition(),a,b)&&(draft||MachineAccess.point(level,e.blockPosition(),"read"))&&safe(e)&&(z.entityType.isBlank()||z.entityType.equals(net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString())))out.add(new Bin(e.blockPosition().immutable(),(Container)e,e.getUUID().toString()));
        out.sort(Comparator.comparing(Bin::p).thenComparing(Bin::key));return out;
    }
    static Map<String,String> classify(ServerLevel level,Zone zone,Map<String,Object> report){
        var map=new TreeMap<String,String>();var bad=new ArrayList<String>();
        var bins=scan(level,zone,true,true);
        report.put("containers",bins.size());
        if(bins.isEmpty())throw new IllegalArgumentException("未识别到容器，请检查选框和容器类型");
        for(var bin:bins){
            String key="";
            for(int i=0;i<bin.c().getContainerSize();i++){
                var s=bin.c().getItem(i);
                if(s.isEmpty())continue;
                if(!CraftBatch.usable(s)||BoxedItems.shulker(s)||!key.isEmpty()&&!key.equals(WorldAccess.item(s))){bad.add(bin.key());key="";break;}
                key=WorldAccess.item(s);
            }
            if(!key.isEmpty())map.put(bin.key(),key);
        }
        report.put("bindings",map);report.put("mixed",bad);report.put("mapped",map.size());report.put("empty",bins.size()-bad.size()-map.size());
        if(!bad.isEmpty())throw new IllegalArgumentException("发现 "+bad.size()+" 个杂箱或特殊物品，旧对应关系已保留。请检查 "+bad.stream().limit(6).toList());
        return map;
    }
}
