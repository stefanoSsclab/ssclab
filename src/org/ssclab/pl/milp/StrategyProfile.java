package org.ssclab.pl.milp;

/**
 * Algorithmic search strategy profiles for the SSC-LP Branch-and-Cut MILP solver.
 *
 * <p>SSC-LP combines two complementary layers to accelerate convergence to a proven optimum:</p>
 * <ul>
 *   <li><b>Strategy selection ({@link #AUTO} by default):</b> immediately after Presolve and
 *       the presolved Root LP, the solver extracts 18 scale-invariant structural and Root-LP
 *       features and selects a strategy profile via a zero-dependency, offline-trained
 *       Bayesian classifier with confidence-gated fallback to {@link #BALANCED}.</li>
 *   <li><b>Online dynamic adaptation (enabled by default):</b> during Branch-and-Cut, worker
 *       threads continuously adapt rounding frequency (exponential backoff with reset on
 *       incumbent improvements), tree-cut separation depth/cadence (EMA-guided throttling),
 *       and Best-Bound / Best-Estimate node selection balance (based on relative gap and
 *       primal stagnation).</li>
 * </ul>
 *
 * <p>Strategy profiles adjust <em>only</em> algorithmic parameters (root/tree cutting planes,
 * binary probing, reliability strong branching, plunging depth, RINS cadence, and initial
 * node-selection bias). Numerical feasibility, optimality, integrality, and pivot tolerances
 * are <strong>never</strong> modified by any profile.</p>
 *
 * @see MILP#setStrategyProfile(StrategyProfile)
 * @see MILP#setDynamicAdaptation(boolean)
 * @see MILP#getLastResolvedProfile()
 */
public enum StrategyProfile {

    /**
     * <b>Default — Automatic Bayesian selection.</b>
     *
     * <p>Extracts 18 structural and Root-LP features after Presolve and Root LP, then
     * selects the most promising profile using frozen offline-trained Gaussian Naive Bayes
     * weights (zero external ML dependencies). When posterior confidence is below the safety
     * threshold, automatically falls back to {@link #BALANCED}.</p>
     *
     * <p><b>When to use:</b> general-purpose default when solving mixed or unknown MILP
     * workloads where manual tuning is undesirable.</p>
     */
    AUTO,

    /**
     * <b>Balanced general-purpose profile.</b>
     *
     * <p>Maintains balanced root/tree cutting planes, root binary probing, standard
     * reliability strong branching, moderate plunge depth, and a 20% Best-Estimate /
     * 80% Best-Bound node selection baseline.</p>
     *
     * <p><b>When to use:</b> when you want deterministic profile behavior across runs
     * without automatic profile switching, or as a clean baseline for benchmarking
     * (combine with {@code setDynamicAdaptation(false)} to disable online adaptation as well).</p>
     */
    BALANCED,

    /**
     * <b>Aggressive cutting planes and bound tightening.</b>
     *
     * <p>Increases root cut rounds, cuts per round, cut-pool budget, and tree-cut depth/rounds
     * (GMI, MIR/c-MIR, Lifted Cover, Clique, Flow Cover), paired with a stronger Best-Bound
     * bias to close the dual bound quickly.</p>
     *
     * <p><b>When to use:</b> network-design, fixed-charge / flow, Big-M, and general-integer
     * formulations with wide initial LP-relaxation gaps where cutting planes tighten the
     * dual bound substantially.</p>
     */
    CUTS_HEAVY,

    /**
     * <b>Primal feasibility and incumbent-improvement focus.</b>
     *
     * <p>Reduces initial cut overhead to enter search earlier, deepens root fractional diving,
     * runs rounding and RINS more frequently, deepens plunging, and increases the Best-Estimate
     * share in node selection.</p>
     *
     * <p><b>When to use:</b> tightly constrained equality-heavy models, scheduling, timetabling,
     * and feasibility-hard MILPs where finding a strong feasible incumbent early is critical
     * (or when running with {@link MILP#setJustTakeFeasibleSolution(boolean)}).</p>
     */
    PRIMAL_HEURISTIC,

    /**
     * <b>Low-overhead, high-throughput branching.</b>
     *
     * <p>Limits root cut rounds, disables tree cuts and root binary probing, and uses a
     * lightweight strong-branching budget with longer plunges to enter Branch-and-Bound
     * immediately and maximize node throughput.</p>
     *
     * <p><b>When to use:</b> models with low Root-LP fractionality, large sparse set-packing /
     * set-covering instances, or problems where heavy root separation and probing add
     * overhead without closing significant gap.</p>
     */
    FAST_BRANCH,

    /**
     * <b>High-accuracy reliability strong branching.</b>
     *
     * <p>Raises the pseudo-cost reliability threshold, evaluates more strong-branching
     * candidates with higher LP iteration limits at both root and tree nodes, and uses
     * shorter plunges to stay focused on the highest-priority open nodes.</p>
     *
     * <p><b>When to use:</b> hard combinatorial binary problems, highly dual-degenerate
     * formulations, and models with high fractionality where branching-variable quality
     * dramatically shrinks the search tree.</p>
     */
    STRONG_BRANCH_DEEP
}
