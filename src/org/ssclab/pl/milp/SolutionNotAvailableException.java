package org.ssclab.pl.milp;

import org.ssclab.pl.milp.simplex.SimplexException;

/**
 * Thrown when attempting to retrieve a primal or dual solution from {@link LP} or {@link MILP}
 * when no solution is available (for example, before {@code resolve()} has been called, or when
 * the problem is infeasible, unbounded, hit the iteration limit, or was solved in feasible-only mode
 * when requesting a dual solution).
 *
 * <p>Extends {@link SimplexException} for full backward compatibility with existing callers.</p>
 */
public class SolutionNotAvailableException extends SimplexException {

    private static final long serialVersionUID = 1L;

    public SolutionNotAvailableException(String message) {
        super(message);
    }
}
