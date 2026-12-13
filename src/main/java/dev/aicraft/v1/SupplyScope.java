package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.properties.ChestType;
import static dev.aicraft.v1.ProjectStock.*;

/** Save-wide source restrictions. Explicit delivery bins are separate from supply sources. */
final class SupplyScope {
    static final List<String> MODES=List.of("auto","registered","areas");
    String mode="auto";
    int radius=24;
    List<Area> areas=new ArrayList<>();
    record Area(String dimension,int x,int y,int z,int u,int v,int w,boolean deny){
        boolean contains(String dim,BlockPos p){
            return dimension.equals(dim)&&p.getX()>=x&&p.getX()<=u&&p.getY()>=y&&p.getY()<=v&&p.getZ()>=z&&p.getZ()<=w;
        }
        String label(){return (deny?"禁用 ":"允许 ")+dimension.replace("minecraft:","")+" "+x+" "+y+" "+z+" → "+u+" "+v+" "+w;}
    }
    String label(){return switch(mode){case "auto"->"附近 "+radius+" 格及已知货源";case "registered"->"仅登记点";default->"仅允许区";};}
    void edit(ServerPlayer owner,String value){
        String[] v=value.strip().split("[,，\\s]+");
        switch(v[0]){
            case "mode" -> {
                if(!MODES.contains(v[1]))throw new IllegalArgumentException("未知取货范围");
                mode=v[1];
            }
            case "radius" -> {
                int n=Integer.parseInt(v[1]);
                if(n<1||n>64)throw new IllegalArgumentException("搜索半径为 1 至 64 格");
                radius=n;
            }
            case "remove" -> areas.remove(Integer.parseInt(v[1]));
            case "allow","deny" -> {
                if(v.length!=7||areas.size()>=32)throw new IllegalArgumentException("请输入两角的六个坐标，最多 32 区");
                int[] a=Arrays.stream(v).skip(1).mapToInt(Integer::parseInt).toArray();
                for(int n:a)if(n < -30000000||n>30000000)throw new IllegalArgumentException("坐标超出范围");
                int x=Math.min(a[0],a[3]),z=Math.min(a[2],a[5]),u=Math.max(a[0],a[3]),w=Math.max(a[2],a[5]);
                if(v[0].equals("allow")&&((long)(u>>4)-(x>>4)+1)*((w>>4)-(z>>4)+1)>256)
                    throw new IllegalArgumentException("每个允许区最多覆盖 256 区块");
                areas.add(new Area(WorldAccess.dimension(owner.level()),x,Math.min(a[1],a[4]),z,u,Math.max(a[1],a[4]),w,v[0].equals("deny")));
            }
            default -> throw new IllegalArgumentException("未知范围操作");
        }
    }
    boolean restricted(){return !"auto".equals(mode)||areas.stream().anyMatch(Area::deny);}
    boolean allows(String dim,BlockPos pos){
        boolean ok="auto".equals(mode)||"registered".equals(mode);
        for(var a:areas)if(a.contains(dim,pos)){
            if(a.deny)return false;
            if("areas".equals(mode))ok=true;
        }
        return ok;
    }
    boolean discover(ProjectDesk d){return !d.order.warehouse()&&!"registered".equals(mode);}
    static List<BlockPos> parts(ServerLevel world,BlockPos pos){
        var state=world==null?null:WorldAccess.state(world,pos);
        if(state!=null&&state.getBlock() instanceof ChestBlock&&state.getValue(ChestBlock.TYPE)!=ChestType.SINGLE)
            return List.of(pos,pos.relative(ChestBlock.getConnectedDirection(state)));
        var other=Warehouse.partner(world,pos);return other==null?List.of(pos):List.of(pos,other);
    }
    static boolean atPos(Port p,String dim,BlockPos pos){return p.dimension().equals(dim)&&p.pos().equals(pos);}
    Port bind(ProjectDesk d,Port port){
        if(port.site()||port.furnace()||!port.machine().isEmpty())return port;
        String id=d.machines.projectZone(port.dimension(),port.pos(),"products");
        return id.isEmpty()?port:new Port(port.type(),port.dimension(),port.x(),port.y(),port.z(),port.waitTicks(),port.keep(),id);
    }
    boolean permits(ProjectDesk d,Port p){
        if(p.site())return d.order.sites(d).contains(p);
        boolean registered=d.config.ports.stream().anyMatch(r->atPos(r,p.dimension(),p.pos())&&bind(d,r).equals(p));
        if(!discover(d)&&!registered||d.order.warehouse()&&(p.furnace()||!p.machine().isEmpty()))return false;
        var level=MachineFiles.level(d.server,p.dimension());
        if(level==null)return false;
        for(var pos:parts(level,p.pos())){
            if(!MachineAccess.point(level,pos,"take")||!allows(p.dimension(),pos))return false;
            if(d.order.sites(d).stream().anyMatch(s->atPos(s,p.dimension(),pos)))return false;
            if(d.plan!=null&&d.plan.spec.dimension().equals(p.dimension())&&d.plan.cells.containsKey(PrintBlueprint.key(pos)))return false;
            for(var port:d.config.ports)if(atPos(port,p.dimension(),pos)&&!bind(d,port).equals(p))return false;
            if(WorldAccess.state(level,pos)==null){
                if(!pos.equals(p.pos()))return false;
                continue;
            }
            var be=level.getBlockEntity(pos);
            if(be instanceof BaseContainerBlockEntity b&&b.isLocked()||be instanceof RandomizableContainerBlockEntity r&&r.getLootTable()!=null)return false;
            if(!p.machine().isEmpty()&&d.machines.zones(p.machine()).stream().anyMatch(z->z.dimension.equals(p.dimension())&&z.has(pos)&&!z.role.equals("保护范围")&&!z.source()))return false;
            if(!registered){
                if(p.furnace()){
                    if(!level.getBlockState(pos).is(Blocks.FURNACE)||!d.machines.projectZone(p.dimension(),pos,"supplies").isEmpty())return false;
                }else if(p.machine().isEmpty()){
                    if(!ordinary(d,level,pos))return false;
                }else if(!p.machine().equals(d.machines.projectZone(p.dimension(),pos,"products"))
                        ||!d.machines.projectZone(p.dimension(),pos,"supplies").isEmpty())return false;
            }
        }
        return true;
    }
    private boolean ordinary(ProjectDesk d,ServerLevel world,BlockPos pos){
        var state=world.getBlockState(pos);
        if(!state.is(Blocks.CHEST)&&!state.is(Blocks.BARREL)&&!(state.getBlock() instanceof ShulkerBoxBlock))return false;
        for(var side:Direction.values()){
            var s=WorldAccess.state(world,pos.relative(side));
            if(s==null||s.is(Blocks.HOPPER)||s.is(Blocks.COMPARATOR)||s.is(Blocks.DROPPER))return false;
        }
        var dim=WorldAccess.dimension(world);
        return d.machines.projectZone(dim,pos,"products").isEmpty()&&d.machines.projectZone(dim,pos,"supplies").isEmpty();
    }
}
