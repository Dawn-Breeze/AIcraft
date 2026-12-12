package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;

/** Local terrain evidence. The classification alone grants no movement or flight permissions. */
final class TerrainEnvironment {
    private TerrainEnvironment() {}

    static Integer surfaceY(ServerLevel world,BlockPos pos) {
        var chunk=world.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
        return chunk==null?null:chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,pos.getX()&15,pos.getZ()&15)+1;
    }

    static boolean exposed(ServerLevel world,BlockPos feet) {
        var surface=surfaceY(world,feet);
        if (surface==null || world.isOutsideBuildHeight(feet)) return false;
        return world.dimensionType().hasSkyLight()?world.canSeeSky(feet.above()):feet.getY()>=surface;
    }

    private static boolean openSide(ServerLevel world,BlockPos pos,Integer surface) {
        if (surface==null) return false;
        return world.dimensionType().hasSkyLight()?world.canSeeSky(pos):pos.getY()>=surface;
    }

    static boolean openExit(ServerLevel world,BlockPos feet) {
        if (!exposed(world,feet)) return false;
        int openSides=0;
        for (var direction : Direction.Plane.HORIZONTAL) {
            var side=feet.relative(direction,3);
            if (openSide(world,side,surfaceY(world,side)) && ++openSides>=2) return true;
        }
        return false;
    }

    static Map<String,Object> sample(ServerLevel world,BlockPos feet) {
        Integer surface=surfaceY(world,feet);
        if (surface==null || world.isOutsideBuildHeight(feet)) return Map.of("kind","unknown");
        boolean skylight=world.dimensionType().hasSkyLight();
        boolean skyVisible=skylight && world.canSeeSky(feet.above());
        boolean exposed=skylight?skyVisible:feet.getY()>=surface;
        int loaded=1, openSides=0, deepColumns=surface-feet.getY()>=6?1:0;
        for (var direction : Direction.Plane.HORIZONTAL) {
            var side=feet.relative(direction,3);
            Integer top=surfaceY(world,side);
            if (top==null) continue;
            loaded++;
            if (openSide(world,side,top)) openSides++;
            if (top-feet.getY()>=6) deepColumns++;
        }
        boolean open=exposed && openSides>=2;
        String kind=open?"surface":loaded>=3 && deepColumns>=3?"cave":"covered";
        var facts=new LinkedHashMap<String,Object>();
        facts.put("kind",kind);
        facts.put("surfaceY",surface);
        facts.put("depthBelowSurface",Math.max(0,surface-feet.getY()));
        facts.put("dimensionHasSkylight",skylight);
        facts.put("skyVisible",skyVisible);
        facts.put("sampledColumns",loaded);
        facts.put("openSides",openSides);
        facts.put("openExit",open);
        return facts;
    }
}
