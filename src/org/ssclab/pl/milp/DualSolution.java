package org.ssclab.pl.milp;

import org.ssclab.pl.milp.simplex.SimplexException;

/**
 * Represents the optimal dual solution of a Linear Programming (LP) problem,
 * expressed in the coordinate space of the original primal formulation.
 *
 * <p>As a sub-interface of {@link Solution}:</p>
 * <ul>
 *   <li>{@link #getVariables()} returns the dual variables (one per original constraint),
 *       each carrying its shadow price value and dual sign/bounds.</li>
 *   <li>{@link #getValuesSolution()} returns the vector of shadow prices {@code y_1, ..., y_m}.</li>
 *   <li>{@link #getOptimumValue()} and {@link #getValue()} return the dual optimal objective value
 *       (equal to the primal optimal value by strong duality).</li>
 *   <li>{@link #getSolutionConstraint()} returns the dual constraints {@code a_j^T y} vs {@code c_j}
 *       associated with each original primal variable.</li>
 * </ul>
 *
 * <p>Sign conventions (marginal value of relaxing/tightening the RHS {@code b_i} in the original sense):</p>
 * <ul>
 *   <li><b>MAX</b>: {@code <=} constraint has {@code y_i >= 0}; {@code >=} constraint has {@code y_i <= 0};
 *       {@code =} constraint has {@code y_i} free.</li>
 *   <li><b>MIN</b>: {@code <=} constraint has {@code y_i <= 0}; {@code >=} constraint has {@code y_i >= 0};
 *       {@code =} constraint has {@code y_i} free.</li>
 * </ul>
 *
 * <p>Reduced costs are always defined as {@code r_j = c_j - a_j^T y} in the original objective sense.</p>
 */
public interface DualSolution extends Solution {

    /**
     * Returns a copy of the shadow prices ({@code y_1, ..., y_m}) ordered according
     * to the original constraints of the primal problem.
     *
     * @return array of shadow prices
     */
    double[] getShadowPrices();

    /**
     * Returns the shadow price associated with the named constraint.
     *
     * @param constraintName constraint name (or default {@code "constraint1"}, {@code "constraint2"}, ...)
     * @return the shadow price {@code y_i}
     * @throws SimplexException if no constraint with the given name exists
     */
    double getShadowPrice(String constraintName) throws SimplexException;

    /**
     * Returns a copy of the reduced costs ({@code r_j = c_j - a_j^T y}) ordered according
     * to the original variables of the primal problem.
     *
     * @return array of reduced costs
     */
    double[] getReducedCosts();

    /**
     * Returns the reduced cost associated with the named primal variable.
     *
     * @param varName name of the original primal variable
     * @return the reduced cost {@code r_j}
     * @throws SimplexException if no variable with the given name exists
     */
    double getReducedCost(String varName) throws SimplexException;
}
