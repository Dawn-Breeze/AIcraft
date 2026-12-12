package dev.aicraft.v1;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;

/** Bounded, advisory L1 distance fields. Live opening checks still own the decision to break. */
final class FluidClearance {
    private static final int[] WATER={30,30,15,6,2};
    private static final int[] LAVA={120,120,80,35,12,3,3};
    private static final int[] NETHER={200,200,150,80,35,10,10};
    private final int[] lavaCost;
    private final int radius, side, plane, cells;
    private final byte[] water,lava;
    private final int[] queue;
    private int x0,y0,z0,section,offset,head,tail;
    private boolean done;

    FluidClearance(ServerLevel world,int steps) {
        lavaCost=world.dimension()==Level.NETHER?NETHER:LAVA;
        radius=steps+8;
        side=2*radius+1;
        plane=side*side;
        cells=plane*side;
        water=new byte[cells];
        lava=new byte[cells];
        queue=new int[2*cells];
    }

    void begin(BlockPos center) {
        x0=center.getX()-radius;
        y0=center.getY()-radius;
        z0=center.getZ()-radius;
        section=offset=head=tail=0;
        done=false;
        Arrays.fill(water,(byte)-1);
        Arrays.fill(lava,(byte)-1);
    }

    boolean tick(ServerLevel world,long deadline) {
        if (done) return true;
        int nx=((x0+side-1)>>4)-(x0>>4)+1;
        int ny=((y0+side-1)>>4)-(y0>>4)+1;
        int nz=((z0+side-1)>>4)-(z0>>4)+1;
        while (section<nx*ny*nz) {
            if (System.nanoTime()>=deadline) return false;
            int cx=(x0>>4)+section%nx, cz=(z0>>4)+section/nx%nz, cy=(y0>>4)+section/(nx*nz);
            var chunk=world.getChunkSource().getChunkNow(cx,cz);
            int sy=world.getSectionIndexFromSectionY(cy);
            if (chunk!=null && sy>=0 && sy<chunk.getSections().length) {
                var slice=chunk.getSection(sy);
                if (offset!=0 || slice.maybeHas(s->!s.getFluidState().isEmpty())) {
                    while (offset<4096) {
                        if ((offset&255)==0 && System.nanoTime()>=deadline) return false;
                        int ix=offset&15,iz=(offset>>4)&15,iy=offset>>8;
                        offset++;
                        int x=cx*16+ix-x0,y=cy*16+iy-y0,z=cz*16+iz-z0;
                        if (x<0 || y<0 || z<0 || x>=side || z>=side || y>=side) continue;
                        var fluid=slice.getBlockState(ix,iy,iz).getFluidState();
                        if (fluid.isEmpty()) continue;
                        boolean hot=fluid.is(FluidTags.LAVA);
                        visit(x+z*side+y*plane,hot?lava:water,0);
                    }
                }
            }
            section++;
            offset=0;
        }
        while (head<tail) {
            if ((head&255)==0 && System.nanoTime()>=deadline) return false;
            int id=queue[head++];
            var field=id>=cells?lava:water;
            int index=id%cells,d=field[index]+1;
            if (d>=(field==lava?lavaCost:WATER).length) continue;
            int x=index%side,z=index/side%side;
            if (x>0) visit(index-1,field,d);
            if (x+1<side) visit(index+1,field,d);
            if (z>0) visit(index-side,field,d);
            if (z+1<side) visit(index+side,field,d);
            if (index>=plane) visit(index-plane,field,d);
            if (index<cells-plane) visit(index+plane,field,d);
        }
        return done=true;
    }

    private void visit(int index,byte[] field,int distance) {
        if (field[index]!=-1) return;
        field[index]=(byte)distance;
        queue[tail++]=index+(field==lava?cells:0);
    }

    int cost(BlockPos pos) {
        int x=pos.getX()-x0,y=pos.getY()-y0,z=pos.getZ()-z0;
        if (x<0 || y<0 || z<0 || x>=side || y>=side || z>=side) return 0;
        int index=x+z*side+y*plane;
        return Math.max(water[index]<0?0:WATER[water[index]],lava[index]<0?0:lavaCost[lava[index]]);
    }
}
