package org.ssclab.pl.milp2;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.ssclab.pl.milp.StrategyProfile;

/**
 * Thread-safe performance and numerical diagnostic statistics for MILP2.
 */
public final class SolverStats {

    public final AtomicLong nodesExplored = new AtomicLong();
    public final AtomicLong nodesPrunedByBound = new AtomicLong();
    public final AtomicLong nodesPrunedByInfeasibility = new AtomicLong();
    public final AtomicLong lpSolves = new AtomicLong();
    public final AtomicLong simplexIterations = new AtomicLong();
    public final AtomicLong strongBranchCalls = new AtomicLong();
    public final AtomicLong strongBranchIterations = new AtomicLong();

    public final AtomicLong lpTimeNanos = new AtomicLong();
    public final AtomicLong cutTimeNanos = new AtomicLong();
    public final AtomicLong presolveTimeNanos = new AtomicLong();
    public volatile long totalTimeNanos;

    public final AtomicInteger cutsGenerated = new AtomicInteger();
    public final AtomicInteger cutsAdded = new AtomicInteger();
    public final AtomicInteger gmiCuts = new AtomicInteger();
    public final AtomicInteger mirCuts = new AtomicInteger();
    public final AtomicInteger coverCuts = new AtomicInteger();
    public final AtomicInteger cliqueCuts = new AtomicInteger();
    public final AtomicInteger flowCoverCuts = new AtomicInteger();

    public final AtomicInteger heuristicSolutions = new AtomicInteger();

    public volatile int presolveRowsBefore;
    public volatile int presolveRowsAfter;
    public volatile int presolveColsBefore;
    public volatile int presolveColsAfter;
    public volatile int presolveFixedVars;
    public volatile int presolveBoundTightenings;

    public volatile double rootRelaxedObj = Double.NaN;
    public volatile double rootAfterCutsObj = Double.NaN;
    public volatile double bestBound = Double.NaN;
    public volatile double incumbentObj = Double.NaN;

    public volatile double maxPrimalResidual;
    public volatile double maxDualResidual;

    public volatile StrategyProfile resolvedProfile = StrategyProfile.BALANCED;
    public volatile boolean dynamicAdaptationEnabled = false;
    public volatile ModelFeatures modelFeatures;

    public void recordResidual(double primalRes, double dualRes) {
        if (primalRes > maxPrimalResidual) {
            maxPrimalResidual = primalRes;
        }
        if (dualRes > maxDualResidual) {
            maxDualResidual = dualRes;
        }
    }
}
