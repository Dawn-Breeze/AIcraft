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

package dev.aicraft.baritone.utils.pathing;

import dev.aicraft.baritone.api.pathing.calc.IPath;
import dev.aicraft.baritone.api.utils.BetterBlockPos;
import dev.aicraft.baritone.api.utils.Helper;
import dev.aicraft.baritone.api.utils.IPlayerContext;
import dev.aicraft.baritone.pathing.movement.CalculationContext;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;

public final class Favoring {

    private final Long2DoubleOpenHashMap favorings;

    public Favoring(IPath previous, CalculationContext context) { // create one just from previous path, no mob avoidances
        favorings = new Long2DoubleOpenHashMap();
        favorings.defaultReturnValue(1.0D);
        double coeff = context.backtrackCostFavoringCoefficient;
        if (coeff != 1D && previous != null) {
            previous.positions().forEach(pos -> favorings.put(BetterBlockPos.longHash(pos), coeff));
        }
    }

    public Favoring() {
        favorings=new Long2DoubleOpenHashMap();
        favorings.defaultReturnValue(1.0D);
    }

    public void penalize(int x,int y,int z,double multiplier) {
        long hash=BetterBlockPos.longHash(x,y,z);
        favorings.put(hash,Math.max(favorings.get(hash),multiplier));
    }

    public boolean isEmpty() {
        return favorings.isEmpty();
    }

    public double calculate(long hash) {
        return favorings.get(hash);
    }
}
