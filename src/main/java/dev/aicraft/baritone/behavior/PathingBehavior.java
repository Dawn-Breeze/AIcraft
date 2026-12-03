package dev.aicraft.baritone.behavior;

import dev.aicraft.baritone.Baritone;
import dev.aicraft.baritone.api.utils.BetterBlockPos;
import dev.aicraft.baritone.api.utils.IPlayerContext;
import dev.aicraft.baritone.pathing.calc.AbstractNodeCostSearch;
import dev.aicraft.baritone.pathing.movement.CalculationContext;
import java.util.Optional;

public final class PathingBehavior {
    public final Baritone baritone;
    public final IPlayerContext ctx;
    private CalculationContext context;
    private BetterBlockPos start;
    private AbstractNodeCostSearch search;

    public PathingBehavior(Baritone baritone) {
        this.baritone = baritone;
        this.ctx = baritone.getPlayerContext();
    }

    public void prepareTick() { context = null; }
    public void setSearch(AbstractNodeCostSearch value) { search = value; }
    public Optional<AbstractNodeCostSearch> getInProgress() { return Optional.ofNullable(search); }
    public void setStart(BetterBlockPos pos) { start = pos; }
    public BetterBlockPos pathStart() { return start == null ? ctx.playerFeet() : start; }
    public CalculationContext secretInternalGetCalculationContext() {
        if (context == null) context = new CalculationContext(baritone);
        return context;
    }
}
