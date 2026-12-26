/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package dev.aicraft.baritone.pathing.calc;

import dev.aicraft.baritone.Baritone;
import dev.aicraft.baritone.api.pathing.calc.IPath;
import dev.aicraft.baritone.api.pathing.goals.Goal;
import dev.aicraft.baritone.api.pathing.movement.ActionCosts;
import dev.aicraft.baritone.api.utils.BetterBlockPos;
import dev.aicraft.baritone.api.utils.SettingsUtil;
import dev.aicraft.baritone.pathing.calc.openset.BinaryHeapOpenSet;
import dev.aicraft.baritone.pathing.movement.CalculationContext;
import dev.aicraft.baritone.pathing.movement.Moves;
import dev.aicraft.baritone.utils.pathing.BetterWorldBorder;
import dev.aicraft.baritone.utils.pathing.Favoring;
import dev.aicraft.baritone.utils.pathing.MutableMoveResult;

import java.util.Optional;

/**
 * The actual A* pathfinding
 *
 * @author leijurv
 */
public final class AStarPathFinder extends AbstractNodeCostSearch {

    private final Favoring favoring;
    private final CalculationContext calcContext;

    public AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context) {
        super(realStart, startX, startY, startZ, goal, context);
        this.favoring = favoring;
        this.calcContext = context;
    }

    private static final int MAX_NODES = 18_000;
    private final BinaryHeapOpenSet openSet = new BinaryHeapOpenSet();
    private final double[] bestHeuristicSoFar = new double[COEFFICIENTS.length];
    private final MutableMoveResult res = new MutableMoveResult();
    private final java.util.Set<net.minecraft.world.level.ChunkPos> unloaded = new java.util.LinkedHashSet<>();
    private int numNodes, movementChecks, impossibleMoves;
    public int movementChecks(){return movementChecks;}
    public int impossibleMoves(){return impossibleMoves;}
    private boolean initialized;
    private boolean resolved;
    private boolean exploreFrontier;
    private PathNode frontier;
    private Optional<IPath> result = Optional.empty();
    private java.util.function.Predicate<Moves> movementFilter = move -> true;
    private java.util.function.BiPredicate<net.minecraft.core.BlockPos,net.minecraft.core.BlockPos> transitionFilter;

    /** Restrict a planning-only search to transitions its owning executor can safely perform. */
    public void movementFilter(java.util.function.Predicate<Moves> filter) { movementFilter=filter; }
    public void transitionFilter(java.util.function.BiPredicate<net.minecraft.core.BlockPos,net.minecraft.core.BlockPos> filter) { transitionFilter=filter; }

    /**
     * Run a bounded slice of Baritone A* on the server tick thread. Preserve the heap,
     * node costs and best-segment candidates for the next tick.
     */
    public boolean advance(long budgetNanos) {
        if (resolved) return true;
        if (!initialized) {
            initialized = true;
            startNode = getNodeAtPosition(startX, startY, startZ, BetterBlockPos.longHash(startX, startY, startZ));
            startNode.cost = 0;
            startNode.combinedCost = startNode.estimatedCostToGoal;
            openSet.insert(startNode);
            for (int i = 0; i < bestHeuristicSoFar.length; i++) {
                bestHeuristicSoFar[i] = startNode.estimatedCostToGoal;
                bestSoFar[i] = startNode;
            }
        }
        int minY = calcContext.world.getMinY();
        int maxY = minY + calcContext.world.getHeight() - 1;
        BetterWorldBorder worldBorder = calcContext.worldBorder;
        boolean isFavoring = !favoring.isEmpty();
        double minimumImprovement = Baritone.settings().minimumImprovementRepropagation.value ? MIN_IMPROVEMENT : 0;
        Moves[] allMoves = Moves.values();
        long deadline = System.nanoTime() + budgetNanos;
        int endOfSlice = Math.min(MAX_NODES, numNodes + 128);
        while (!openSet.isEmpty() && numNodes < endOfSlice && !cancelRequested) {
            if (System.nanoTime() - deadline >= 0) return false;
            PathNode currentNode = openSet.removeLowest();
            mostRecentConsidered = currentNode;
            numNodes++;
            if (goal.isInGoal(currentNode.x, currentNode.y, currentNode.z)) {
                return resolve(Optional.of(new Path(realStart, startNode, currentNode, numNodes, goal, calcContext)));
            }
            for (Moves moves : allMoves) {
                if (!movementFilter.test(moves)) continue;
                int newX = currentNode.x + moves.xOffset;
                int newZ = currentNode.z + moves.zOffset;
                if (!calcContext.getBaritone().allowsPathPosition(newX,newZ)) continue;
                if (!moves.dynamicXZ && !worldBorder.entirelyContains(newX, newZ)) {
                    continue;
                }
                if (!loaded(newX,newZ)) {
                    if (exploreFrontier && currentNode.previous!=null && (frontier==null
                            || currentNode.estimatedCostToGoal<frontier.estimatedCostToGoal)) frontier=currentNode;
                    continue;
                }
                if (currentNode.y + moves.yOffset > maxY || currentNode.y + moves.yOffset < minY) {
                    continue;
                }
                res.reset();
                moves.apply(calcContext, currentNode.x, currentNode.y, currentNode.z, res);
                double actionCost = res.cost;
                movementChecks++;
                if (actionCost >= ActionCosts.COST_INF) {
                    impossibleMoves++;
                    continue;
                }
                if (actionCost <= 0 || Double.isNaN(actionCost)) {
                    throw new IllegalStateException(String.format(
                            "%s from %s %s %s calculated implausible cost %s",
                            moves,
                            SettingsUtil.maybeCensor(currentNode.x),
                            SettingsUtil.maybeCensor(currentNode.y),
                            SettingsUtil.maybeCensor(currentNode.z),
                            actionCost));
                }
                // check destination after verifying it's not COST_INF -- some movements return COST_INF without adjusting the destination
                if (res.y < minY || res.y > maxY || !loaded(res.x,res.z)
                        || !calcContext.getBaritone().allowsPathPosition(res.x, res.z)
                        || !dev.aicraft.v1.MachineAccess.path(calcContext.getBaritone().getPlayerContext().world(),new net.minecraft.core.BlockPos(res.x,res.y,res.z))
                        || moves.dynamicXZ && !worldBorder.entirelyContains(res.x, res.z)) {
                    continue;
                }
                if (!moves.dynamicXZ && (res.x != newX || res.z != newZ)) {
                    throw new IllegalStateException(String.format(
                            "%s from %s %s %s ended at x z %s %s instead of %s %s",
                            moves,
                            SettingsUtil.maybeCensor(currentNode.x),
                            SettingsUtil.maybeCensor(currentNode.y),
                            SettingsUtil.maybeCensor(currentNode.z),
                            SettingsUtil.maybeCensor(res.x),
                            SettingsUtil.maybeCensor(res.z),
                            SettingsUtil.maybeCensor(newX),
                            SettingsUtil.maybeCensor(newZ)));
                }
                if (!moves.dynamicY && res.y != currentNode.y + moves.yOffset) {
                    throw new IllegalStateException(String.format(
                            "%s from %s %s %s ended at y %s instead of %s",
                            moves,
                            SettingsUtil.maybeCensor(currentNode.x),
                            SettingsUtil.maybeCensor(currentNode.y),
                            SettingsUtil.maybeCensor(currentNode.z),
                            SettingsUtil.maybeCensor(res.y),
                            SettingsUtil.maybeCensor(currentNode.y + moves.yOffset)));
                }
                if (transitionFilter!=null && !transitionFilter.test(new net.minecraft.core.BlockPos(currentNode.x,currentNode.y,currentNode.z),
                        new net.minecraft.core.BlockPos(res.x,res.y,res.z))) continue;
                long hashCode = BetterBlockPos.longHash(res.x, res.y, res.z);
                if (isFavoring) {
                    // see issue #18
                    actionCost *= favoring.calculate(hashCode);
                }
                PathNode neighbor = getNodeAtPosition(res.x, res.y, res.z, hashCode);
                double tentativeCost = currentNode.cost + actionCost;
                if (neighbor.cost - tentativeCost > minimumImprovement) {
                    neighbor.previous = currentNode;
                    neighbor.cost = tentativeCost;
                    neighbor.combinedCost = tentativeCost + neighbor.estimatedCostToGoal;
                    if (neighbor.isOpen()) {
                        openSet.update(neighbor);
                    } else {
                        openSet.insert(neighbor);//dont double count, dont insert into open set if it's already there
                    }
                    for (int i = 0; i < COEFFICIENTS.length; i++) {
                        double heuristic = neighbor.estimatedCostToGoal + neighbor.cost / COEFFICIENTS[i];
                        if (bestHeuristicSoFar[i] - heuristic > minimumImprovement) {
                            bestHeuristicSoFar[i] = heuristic;
                            bestSoFar[i] = neighbor;
                        }
                    }
                }
            }
        }
        if (cancelRequested) return resolve(Optional.empty());
        if (openSet.isEmpty() || numNodes==MAX_NODES) {
            var best=bestSoFar(false,numNodes);
            if (best.isEmpty() && frontier!=null) return resolve(Optional.of(new Path(realStart,startNode,frontier,numNodes,goal,calcContext)));
            return resolve(best);
        }
        return false;
    }

    public int visitedNodes() { return numNodes; }
    public boolean exhaustedNodeBudget() { return numNodes>=MAX_NODES; }
    public void exploreFrontier(boolean enabled) { exploreFrontier=enabled; }

    public java.util.List<net.minecraft.world.level.ChunkPos> unloadedChunks() { return java.util.List.copyOf(unloaded); }

    private boolean loaded(int x,int z) {
        if (calcContext.isLoaded(x,z)) return true;
        if (unloaded.size()<40) unloaded.add(new net.minecraft.world.level.ChunkPos(x>>4,z>>4));
        return false;
    }

    private boolean resolve(Optional<IPath> path) {
        result = path;
        resolved = true;
        return true;
    }

    @Override
    protected Optional<IPath> calculate0(long primaryTimeout, long failureTimeout) {
        if (!resolved) throw new IllegalStateException("Advance the server search before processing its path");
        return result;
    }
}
