package dev.aicraft.v1;

/** The integrated server publishes a small immutable frame. No world objects reach the HUD. */
public final class ProjectOverlay {
    public record Frame(String title,String line,String counter,int done,int total,int rate,boolean warning) {}
    private static volatile Frame frame;
    private ProjectOverlay(){}
    public static Frame frame(){return frame;}
    static void show(Frame next){frame=next;}
    static void clear(){frame=null;}
}
