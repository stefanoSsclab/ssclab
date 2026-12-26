package org.ssclab.pl.milp2;

import java.util.Arrays;
import java.util.Random;

/**
 * Primal heuristics for finding high-quality feasible integer solutions early:
 * - Lock-guided & simple rounding
 * - Fractional diving with warm-start Dual Simplex
 * - Root L1-distance Feasibility Pump
 *
 * Every candidate is un-presolved and verified strictly against the original MipModel.
 */
public final class PrimalHeuristics {

    private PrimalHeuristics() {
    }

    /**
     * Attempts fast rounding (nearest & lock-guided) on the current LP relaxation.
     * Returns verified original-space solution vector, or null.
     */
    public static double[] tryRounding(
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xLp,
            double[] nodeLb,
            double[] nodeUb,
            SolverConfig config) {

        int n = presolved.numVars;
        if (xLp == null || xLp.length < n) {
            return null;
        }

        // Strategy 1: nearest integer rounding
        double[] cand1 = Arrays.copyOf(xLp, n);
        for (int j = 0; j < n; j++) {
            if (presolved.varType[j] != MipModel.VAR_CONTINUOUS) {
                cand1[j] = clamp(Math.rint(cand1[j]), nodeLb[j], nodeUb[j]);
            }
            if (presolved.isSemicont[j]) {
                if (cand1[j] < presolved.semiLower[j] - config.primalTol) {
                    cand1[j] = (cand1[j] >= 0.5 * presolved.semiLower[j]) ? presolved.semiLower[j] : 0.0;
                }
            }
        }
        double[] orig1 = map.unmapSolution(cand1);
        original.snapIntegers(orig1);
        if (original.verifyFeasibility(orig1, config)) {
            return orig1;
        }

        // Strategy 2: lock-guided rounding using precomputed cached variable locks
        int[] upLocks = presolved.getUpLocks();
        int[] downLocks = presolved.getDownLocks();

        double[] cand2 = Arrays.copyOf(xLp, n);
        for (int j = 0; j < n; j++) {
            if (presolved.varType[j] != MipModel.VAR_CONTINUOUS) {
                double val = cand2[j];
                double fl = Math.floor(val);
                double cl = Math.ceil(val);
                if (Math.abs(val - Math.rint(val)) <= config.intTol) {
                    cand2[j] = Math.rint(val);
                } else if (upLocks[j] < downLocks[j]) {
                    cand2[j] = clamp(cl, nodeLb[j], nodeUb[j]);
                } else if (downLocks[j] < upLocks[j]) {
                    cand2[j] = clamp(fl, nodeLb[j], nodeUb[j]);
                } else {
                    cand2[j] = clamp(Math.rint(val), nodeLb[j], nodeUb[j]);
                }
            }
        }
        double[] orig2 = map.unmapSolution(cand2);
        original.snapIntegers(orig2);
        if (original.verifyFeasibility(orig2, config)) {
            return orig2;
        }

        return null;
    }

    /**
     * Fractional diving heuristic with warm-start Dual Simplex.
     */
    public static double[] tryDiving(
            DualSimplexSolver solver,
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xRootLp,
            double[] nodeLb,
            double[] nodeUb,
            BasisSnapshot snap,
            SolverConfig config,
            SolverStats stats) {

        int n = presolved.numVars;
        if (n == 0 || xRootLp == null) {
            return null;
        }
        int savedRows = solver.getNumRows();
        double[] dLb = Arrays.copyOf(nodeLb, n);
        double[] dUb = Arrays.copyOf(nodeUb, n);
        double[] curX = Arrays.copyOf(xRootLp, n);
        BasisSnapshot curSnap = snap;

        int maxDepth = Math.min(Math.max(60, config.rootDivingMaxDepth), n + 5);
        int backtracks = 0;
        final int maxBacktracks = 6;
        for (int step = 0; step < maxDepth; step++) {
            // Pick fractional variable closest to an integer
            int bestVar = -1;
            double minFracDist = 1.0;
            for (int j = 0; j < n; j++) {
                if (presolved.varType[j] == MipModel.VAR_CONTINUOUS) {
                    continue;
                }
                double dist = Math.abs(curX[j] - Math.rint(curX[j]));
                if (dist > config.intTol && dist < minFracDist) {
                    minFracDist = dist;
                    bestVar = j;
                }
            }
            if (bestVar < 0) {
                // Check semicontinuous
                for (int j = 0; j < n; j++) {
                    if (presolved.isSemicont[j] && curX[j] > config.primalTol
                            && curX[j] < presolved.semiLower[j] - config.primalTol) {
                        bestVar = j;
                        break;
                    }
                }
                if (bestVar < 0) {
                    double[] origX = map.unmapSolution(curX);
                    original.snapIntegers(origX);
                    if (original.verifyFeasibility(origX, config)) {
                        restoreSolver(solver, savedRows, snap, nodeLb, nodeUb);
                        return origX;
                    }
                    break;
                }
            }

            double prevLb = dLb[bestVar];
            double prevUb = dUb[bestVar];
            double altTarget = Double.NaN;
            if (presolved.isSemicont[bestVar] && curX[bestVar] < presolved.semiLower[bestVar] - config.primalTol) {
                if (curX[bestVar] < 0.5 * presolved.semiLower[bestVar]) {
                    dLb[bestVar] = 0.0;
                    dUb[bestVar] = 0.0;
                } else {
                    dLb[bestVar] = Math.max(dLb[bestVar], presolved.semiLower[bestVar]);
                }
            } else {
                double fl = Math.floor(curX[bestVar]);
                double cl = Math.ceil(curX[bestVar]);
                double target = clamp(Math.rint(curX[bestVar]), prevLb, prevUb);
                double other = (Math.abs(target - fl) < 0.5) ? cl : fl;
                if (other >= prevLb - 1e-9 && other <= prevUb + 1e-9 && Math.abs(other - target) > 0.5) {
                    altTarget = clamp(other, prevLb, prevUb);
                }
                dLb[bestVar] = target;
                dUb[bestVar] = target;
            }

            DualSimplexSolver.LpResult res = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
            stats.simplexIterations.addAndGet(res.iterations);
            if (res.status == DualSimplexSolver.LpStatus.INFEASIBLE
                    && !Double.isNaN(altTarget) && backtracks < maxBacktracks) {
                // 1-step flip backtrack to the opposite integer side
                backtracks++;
                dLb[bestVar] = altTarget;
                dUb[bestVar] = altTarget;
                res = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
                stats.simplexIterations.addAndGet(res.iterations);
            }
            if (res.status != DualSimplexSolver.LpStatus.OPTIMAL) {
                break;
            }
            curX = res.primalValues;
            curSnap = res.basis;
        }

        // Try final rounding on curX
        double[] rounded = tryRounding(presolved, original, map, curX, dLb, dUb, config);
        restoreSolver(solver, savedRows, snap, nodeLb, nodeUb);
        return rounded;
    }

    /**
     * Set-partitioning / GUB-aware rounding at the root node:
     * For models with disjoint binary equalities sum_{j in R} x_j = 1 (e.g. assignment, OFDM, scheduling),
     * fixes argmax_{j in R} xLp[j] = 1 (and all others in R to 0) and solves the continuous/remaining LP
     * via warm-start Dual Simplex to obtain a feasible solution quickly.
     */
    public static double[] tryPartitionRounding(
            DualSimplexSolver solver,
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xLp,
            double[] nodeLb,
            double[] nodeUb,
            BasisSnapshot snap,
            SolverConfig config,
            SolverStats stats) {

        int n = presolved.numVars;
        int m = presolved.numRows;
        if (n == 0 || m < 4 || xLp == null) {
            return null;
        }

        // Detect pure binary set-partitioning rows: sum x_j == 1
        int[] partRows = new int[m];
        int partCount = 0;
        for (int i = 0; i < m; i++) {
            if (Double.isInfinite(presolved.rowLhs[i]) || Double.isInfinite(presolved.rowRhs[i])
                    || Math.abs(presolved.rowLhs[i] - 1.0) > 1e-9 || Math.abs(presolved.rowRhs[i] - 1.0) > 1e-9) {
                continue;
            }
            int[] cols = presolved.rowColIdx[i];
            double[] vals = presolved.rowVal[i];
            if (cols.length < 2) {
                continue;
            }
            boolean ok = true;
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                if (presolved.varType[j] != MipModel.VAR_BINARY || Math.abs(vals[k] - 1.0) > 1e-9) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                partRows[partCount++] = i;
            }
        }
        if (partCount < 4) {
            return null;
        }

        int savedRows = solver.getNumRows();
        double[] dLb = Arrays.copyOf(nodeLb, n);
        double[] dUb = Arrays.copyOf(nodeUb, n);
        boolean[] assigned = new boolean[n];

        for (int p = 0; p < partCount; p++) {
            int r = partRows[p];
            int[] cols = presolved.rowColIdx[r];
            int alreadyOne = -1;
            int bestCol = -1;
            double bestVal = -1.0;
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                if (dLb[j] > 0.5) {
                    alreadyOne = j;
                    break;
                }
                if (dUb[j] > 0.5 && !assigned[j] && xLp[j] > bestVal) {
                    bestVal = xLp[j];
                    bestCol = j;
                }
            }
            int pick = (alreadyOne >= 0) ? alreadyOne : bestCol;
            if (pick < 0) {
                return null;
            }
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                double val = (j == pick) ? 1.0 : 0.0;
                dLb[j] = val;
                dUb[j] = val;
                assigned[j] = true;
            }
        }

        DualSimplexSolver.LpResult res = solver.warmStartSolve(snap, dLb, dUb, 400, false);
        stats.simplexIterations.addAndGet(res.iterations);
        double[] sol = null;
        if (res.status == DualSimplexSolver.LpStatus.OPTIMAL && res.primalValues != null) {
            double[] origCand = map.unmapSolution(res.primalValues);
            original.snapIntegers(origCand);
            if (original.verifyFeasibility(origCand, config)) {
                sol = origCand;
            } else {
                sol = tryRounding(presolved, original, map, res.primalValues, dLb, dUb, config);
            }
        }
        restoreSolver(solver, savedRows, snap, nodeLb, nodeUb);
        return sol;
    }

    /**
     * Lightweight Feasibility Pump at the root node if no incumbent has been found yet.
     */
    public static double[] tryFeasibilityPump(
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xLp,
            SolverConfig config) {

        int n = presolved.numVars;
        if (n == 0 || n > 2000 || xLp == null) {
            return null;
        }

        // Build auxiliary L1-distance model on presolved model
        double[] zeroObj = new double[n];
        MipModel pumpModel = new MipModel(
                n, presolved.numRows, false, zeroObj, 0.0,
                presolved.copyLb(), presolved.copyUb(), presolved.varType,
                presolved.isSemicont, presolved.semiLower, presolved.semiUpper,
                presolved.varNames, presolved.rowColIdx, presolved.rowVal,
                presolved.rowLhs, presolved.rowRhs, presolved.sosConstraints);

        double[] xCur = Arrays.copyOf(xLp, n);
        double[] xRounded = new double[n];
        double[] prevRounded = new double[n];
        Arrays.fill(prevRounded, Double.NaN);
        Random rng = new Random(42L);

        for (int iter = 0; iter < 10; iter++) {
            for (int j = 0; j < n; j++) {
                if (presolved.varType[j] != MipModel.VAR_CONTINUOUS) {
                    xRounded[j] = clamp(Math.rint(xCur[j]), presolved.lb[j], presolved.ub[j]);
                } else {
                    xRounded[j] = xCur[j];
                }
            }

            double[] origCand = map.unmapSolution(xRounded);
            original.snapIntegers(origCand);
            if (original.verifyFeasibility(origCand, config)) {
                return origCand;
            }

            // Detect cycle and perturb most fractional vars
            boolean sameAsPrev = true;
            for (int j = 0; j < n; j++) {
                if (presolved.varType[j] != MipModel.VAR_CONTINUOUS && Math.abs(xRounded[j] - prevRounded[j]) > 0.5) {
                    sameAsPrev = false;
                    break;
                }
            }
            if (sameAsPrev) {
                for (int j = 0; j < n; j++) {
                    if (presolved.varType[j] == MipModel.VAR_BINARY && rng.nextDouble() < 0.25) {
                        xRounded[j] = 1.0 - xRounded[j];
                    }
                }
            }
            System.arraycopy(xRounded, 0, prevRounded, 0, n);

            // Set L1 objective towards xRounded on binary variables (and close-to-bound integer vars)
            for (int j = 0; j < n; j++) {
                if (presolved.varType[j] == MipModel.VAR_BINARY) {
                    pumpModel.obj[j] = (xRounded[j] < 0.5) ? 1.0 : -1.0;
                } else if (presolved.varType[j] == MipModel.VAR_INTEGER) {
                    if (xRounded[j] <= presolved.lb[j] + 0.5) pumpModel.obj[j] = 1.0;
                    else if (xRounded[j] >= presolved.ub[j] - 0.5) pumpModel.obj[j] = -1.0;
                    else pumpModel.obj[j] = 0.0;
                } else {
                    pumpModel.obj[j] = 0.0;
                }
            }

            DualSimplexSolver pumpStep = new DualSimplexSolver(pumpModel, config);
            DualSimplexSolver.LpResult res = pumpStep.solveInitial(300);
            if (res.status != DualSimplexSolver.LpStatus.OPTIMAL) {
                break;
            }
            xCur = res.primalValues;
        }
        return null;
    }

    /**
     * Relaxation Induced Neighborhood Search (RINS): fixes integer/binary variables where the
     * current node LP relaxation agrees with the incumbent solution, then solves a small
     * node-limited sub-MIP to discover improved primal incumbents early.
     * Returns a verified original-space solution vector, or null.
     */
    public static double[] tryRins(
            MipModel treeModel,
            MipModel original,
            Presolver.PostsolveMap postMap,
            double[] xLp,
            double[] incumbentOrig,
            SolverConfig config) {
        if (xLp == null || incumbentOrig == null || treeModel == null || postMap == null) {
            return null;
        }
        int n = treeModel.numVars;
        if (n < 6 || xLp.length < n) {
            return null;
        }

        double[] rinsLb = treeModel.copyLb();
        double[] rinsUb = treeModel.copyUb();
        int totalInts = 0;
        int fixedInts = 0;

        for (int j = 0; j < n; j++) {
            if (treeModel.varType[j] == MipModel.VAR_CONTINUOUS || treeModel.isSemicont[j]) {
                continue;
            }
            if (rinsUb[j] - rinsLb[j] <= 1e-6) {
                continue;
            }
            totalInts++;
            int origIdx = postMap.presolvedToOrig[j];
            if (origIdx < 0 || origIdx >= incumbentOrig.length) {
                continue;
            }
            double incVal = incumbentOrig[origIdx];
            if (Math.abs(xLp[j] - incVal) <= 1e-4) {
                double iv = Math.rint(incVal);
                if (iv == -0.0) iv = 0.0;
                if (iv >= rinsLb[j] - 1e-6 && iv <= rinsUb[j] + 1e-6) {
                    rinsLb[j] = iv;
                    rinsUb[j] = iv;
                    fixedInts++;
                }
            }
        }

        int freeInts = totalInts - fixedInts;
        if (fixedInts < 3 || freeInts < 1 || freeInts > Math.min(80, (totalInts * 3) / 4)) {
            return null;
        }

        try {
            MipModel subModel = new MipModel(
                    n, treeModel.numRows, treeModel.maximize, treeModel.obj, treeModel.objOffset,
                    rinsLb, rinsUb, treeModel.varType,
                    treeModel.isSemicont, treeModel.semiLower, treeModel.semiUpper,
                    treeModel.varNames, treeModel.rowColIdx, treeModel.rowVal,
                    treeModel.rowLhs, treeModel.rowRhs, treeModel.sosConstraints);
            SolverConfig subCfg = config.forRinsSubMip(150);
            BranchAndCutSolver subSolver = new BranchAndCutSolver(subModel, subCfg);
            BranchAndCutSolver.SolveOutcome out = subSolver.solve();
            if (out != null && out.incumbentValues != null) {
                double[] origCand = postMap.unmapSolution(out.incumbentValues);
                original.snapIntegers(origCand);
                if (original.verifyFeasibility(origCand, config)) {
                    return origCand;
                }
            }
        } catch (Throwable ignored) {
            // Heuristic sub-MIP failures must never disrupt the main B&C search
        }
        return null;
    }

    private static void restoreSolver(DualSimplexSolver solver, int savedRows, BasisSnapshot snap,
            double[] nodeLb, double[] nodeUb) {
        if (solver.getNumRows() > savedRows) {
            solver.truncateCuts(savedRows);
        }
        if (snap != null) {
            solver.warmStartSolve(snap, nodeLb, nodeUb, 50, false);
        }
    }

    private static double clamp(double val, double lo, double hi) {
        if (!Double.isInfinite(lo) && val < lo) return lo;
        if (!Double.isInfinite(hi) && val > hi) return hi;
        return val;
    }
}
