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
            if (presolved.isSemicont[j]) {
                if (cand2[j] < presolved.semiLower[j] - config.primalTol) {
                    cand2[j] = (cand2[j] >= 0.5 * presolved.semiLower[j]) ? presolved.semiLower[j] : 0.0;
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
     * Multi-strategy guided diving heuristic with warm-start Dual Simplex:
     * - Pass 0: Fractional batch diving (fixes near-integral batches, reaches depth up to 160).
     * - Pass 1: Lock-guided diving (prefers rounding in the direction with fewer constraint locks).
     * Returns the best verified original-space solution found across passes, or null.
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

        double[] bestSol = runSingleDivePass(
                solver, presolved, original, map, xRootLp, nodeLb, nodeUb, snap, config, stats, false);
        double bestObj = (bestSol != null)
                ? original.toInternalObjective(original.evaluateOriginalObjective(bestSol))
                : Double.POSITIVE_INFINITY;

        // Pass 1: Lock-guided diving (only if model is moderate size so root overhead stays tiny)
        if (n <= 2500) {
            double[] lockSol = runSingleDivePass(
                    solver, presolved, original, map, xRootLp, nodeLb, nodeUb, snap, config, stats, true);
            if (lockSol != null) {
                double lockObj = original.toInternalObjective(original.evaluateOriginalObjective(lockSol));
                if (lockObj < bestObj - 1e-9) {
                    bestSol = lockSol;
                }
            }
        }
        return bestSol;
    }

    private static double[] runSingleDivePass(
            DualSimplexSolver solver,
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xRootLp,
            double[] nodeLb,
            double[] nodeUb,
            BasisSnapshot snap,
            SolverConfig config,
            SolverStats stats,
            boolean lockGuided) {

        int n = presolved.numVars;
        int savedRows = solver.getNumRows();
        double[] dLb = Arrays.copyOf(nodeLb, n);
        double[] dUb = Arrays.copyOf(nodeUb, n);
        double[] curX = Arrays.copyOf(xRootLp, n);
        BasisSnapshot curSnap = snap;

        int[] upLocks = lockGuided ? presolved.getUpLocks() : null;
        int[] downLocks = lockGuided ? presolved.getDownLocks() : null;

        int maxSteps = Math.min(Math.max(120, config.rootDivingMaxDepth * 3), n + 10);
        int backtracks = 0;
        final int maxBacktracks = 8;
        int[] batchVars = new int[8];
        double[] batchPrevLb = new double[8];
        double[] batchPrevUb = new double[8];

        for (int step = 0; step < maxSteps; step++) {
            int bestVar = -1;
            double bestScore = Double.POSITIVE_INFINITY;
            int batchCnt = 0;

            for (int j = 0; j < n; j++) {
                if (presolved.varType[j] == MipModel.VAR_CONTINUOUS || dUb[j] - dLb[j] <= config.intTol) {
                    continue;
                }
                double xj = curX[j];
                double dist = Math.abs(xj - Math.rint(xj));
                if (dist <= config.intTol) {
                    continue;
                }
                if (!lockGuided && dist < 0.04 && batchCnt < 8
                        && presolved.varType[j] == MipModel.VAR_BINARY && !presolved.isSemicont[j]) {
                    batchVars[batchCnt++] = j;
                }
                double score;
                if (lockGuided) {
                    int locksDir = (upLocks[j] <= downLocks[j]) ? upLocks[j] : downLocks[j];
                    score = locksDir + 0.5 * dist;
                } else {
                    score = dist;
                }
                if (score < bestScore) {
                    bestScore = score;
                    bestVar = j;
                }
            }

            if (bestVar < 0) {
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

            // Try batch fixing of near-integral vars first in Pass 0
            if (!lockGuided && batchCnt >= 2) {
                for (int b = 0; b < batchCnt; b++) {
                    int vj = batchVars[b];
                    batchPrevLb[b] = dLb[vj];
                    batchPrevUb[b] = dUb[vj];
                    double target = clamp(Math.rint(curX[vj]), dLb[vj], dUb[vj]);
                    dLb[vj] = target;
                    dUb[vj] = target;
                }
                DualSimplexSolver.LpResult bRes = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
                stats.simplexIterations.addAndGet(bRes.iterations);
                if (bRes.status == DualSimplexSolver.LpStatus.OPTIMAL && bRes.primalValues != null) {
                    curX = bRes.primalValues;
                    curSnap = bRes.basis;
                    continue;
                }
                // Revert batch and fall through to single-variable fix on bestVar
                for (int b = 0; b < batchCnt; b++) {
                    int vj = batchVars[b];
                    dLb[vj] = batchPrevLb[b];
                    dUb[vj] = batchPrevUb[b];
                }
            }

            double prevLb = dLb[bestVar];
            double prevUb = dUb[bestVar];
            boolean goUp = false;
            double fl = 0.0;
            double cl = 0.0;
            boolean hasAlt = false;
            if (presolved.isSemicont[bestVar] && curX[bestVar] < presolved.semiLower[bestVar] - config.primalTol) {
                if (curX[bestVar] < 0.5 * presolved.semiLower[bestVar]) {
                    dLb[bestVar] = 0.0;
                    dUb[bestVar] = 0.0;
                } else {
                    dLb[bestVar] = Math.max(dLb[bestVar], presolved.semiLower[bestVar]);
                }
            } else {
                fl = Math.floor(curX[bestVar]);
                cl = Math.ceil(curX[bestVar]);
                if (lockGuided) {
                    if (upLocks[bestVar] < downLocks[bestVar]) {
                        goUp = true;
                    } else if (downLocks[bestVar] < upLocks[bestVar]) {
                        goUp = false;
                    } else {
                        goUp = (curX[bestVar] - fl) >= 0.5;
                    }
                } else {
                    goUp = (curX[bestVar] - fl) >= 0.5;
                }
                // One-sided bound tightening: exact fixing for binaries [0,1], flexible branching for general integers
                if (goUp) {
                    if (cl <= prevUb + 1e-9) {
                        dLb[bestVar] = Math.max(prevLb, cl);
                        hasAlt = (fl >= prevLb - 1e-9);
                    } else {
                        dUb[bestVar] = Math.min(prevUb, fl);
                        goUp = false;
                    }
                } else {
                    if (fl >= prevLb - 1e-9) {
                        dUb[bestVar] = Math.min(prevUb, fl);
                        hasAlt = (cl <= prevUb + 1e-9);
                    } else {
                        dLb[bestVar] = Math.max(prevLb, cl);
                        goUp = true;
                    }
                }
            }

            DualSimplexSolver.LpResult res = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
            stats.simplexIterations.addAndGet(res.iterations);
            if (res.status == DualSimplexSolver.LpStatus.INFEASIBLE && hasAlt && backtracks < maxBacktracks) {
                backtracks++;
                dLb[bestVar] = prevLb;
                dUb[bestVar] = prevUb;
                if (goUp) {
                    dUb[bestVar] = Math.min(prevUb, fl);
                } else {
                    dLb[bestVar] = Math.max(prevLb, cl);
                }
                res = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
                stats.simplexIterations.addAndGet(res.iterations);
            }
            if (res.status != DualSimplexSolver.LpStatus.OPTIMAL || res.primalValues == null) {
                break;
            }
            curX = res.primalValues;
            curSnap = res.basis;
        }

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
        if ((res.status != DualSimplexSolver.LpStatus.OPTIMAL || res.primalValues == null)
                && solver.getNumRows() > presolved.numRows) {
            DualSimplexSolver cleanSolver = new DualSimplexSolver(presolved, config);
            res = cleanSolver.warmStartSolve(null, dLb, dUb, 400, false);
            stats.simplexIterations.addAndGet(res.iterations);
        }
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

        // Pass 2: Covering-Aware Partition Rounding (when Pass 1 failed and binary covering rows sum x_j >= d exist)
        if (sol == null) {
            int[] varToPart = new int[n];
            Arrays.fill(varToPart, -1);
            boolean disjoint = true;
            for (int p = 0; p < partCount; p++) {
                int[] cols = presolved.rowColIdx[partRows[p]];
                for (int k = 0; k < cols.length; k++) {
                    if (varToPart[cols[k]] >= 0) {
                        disjoint = false;
                        break;
                    }
                    varToPart[cols[k]] = p;
                }
                if (!disjoint) break;
            }
            if (disjoint) {
                int[] coverRows = new int[m];
                int[] coverReq = new int[m];
                int coverCount = 0;
                for (int i = 0; i < m; i++) {
                    if (Double.isInfinite(presolved.rowLhs[i]) || presolved.rowLhs[i] < 1.0 - 1e-9
                            || !Double.isInfinite(presolved.rowRhs[i])) {
                        continue;
                    }
                    int[] cols = presolved.rowColIdx[i];
                    double[] vals = presolved.rowVal[i];
                    if (cols.length < 2) continue;
                    boolean okCov = true;
                    for (int k = 0; k < cols.length; k++) {
                        int j = cols[k];
                        if (presolved.varType[j] != MipModel.VAR_BINARY || vals[k] < 1.0 - 1e-9 || varToPart[j] < 0) {
                            okCov = false;
                            break;
                        }
                    }
                    if (okCov) {
                        coverRows[coverCount] = i;
                        coverReq[coverCount] = (int) Math.ceil(presolved.rowLhs[i] - 1e-9);
                        coverCount++;
                    }
                }
                if (coverCount > 0) {
                    double[] cLb = Arrays.copyOf(nodeLb, n);
                    double[] cUb = Arrays.copyOf(nodeUb, n);
                    boolean[] partDone = new boolean[partCount];
                    boolean ok2 = true;

                    // Pre-mark any partitioning row that already has a variable fixed to 1
                    for (int p = 0; p < partCount; p++) {
                        int[] cols = presolved.rowColIdx[partRows[p]];
                        for (int k = 0; k < cols.length; k++) {
                            if (cLb[cols[k]] > 0.5) {
                                int pick = cols[k];
                                for (int q = 0; q < cols.length; q++) {
                                    double v = (cols[q] == pick) ? 1.0 : 0.0;
                                    cLb[cols[q]] = v;
                                    cUb[cols[q]] = v;
                                }
                                partDone[p] = true;
                                break;
                            }
                        }
                    }

                    // Order covering rows by fewest available candidates ascending (tightest first)
                    for (int a = 0; a < coverCount; a++) {
                        for (int b = a + 1; b < coverCount; b++) {
                            if (presolved.rowColIdx[coverRows[b]].length < presolved.rowColIdx[coverRows[a]].length) {
                                int tr = coverRows[a]; coverRows[a] = coverRows[b]; coverRows[b] = tr;
                                int tq = coverReq[a]; coverReq[a] = coverReq[b]; coverReq[b] = tq;
                            }
                        }
                    }

                    // Satisfy covering rows first (picking highest-xLp variable in an unassigned partitioning row)
                    for (int ci = 0; ci < coverCount && ok2; ci++) {
                        int rCov = coverRows[ci];
                        int[] covCols = presolved.rowColIdx[rCov];
                        int have = 0;
                        for (int k = 0; k < covCols.length; k++) {
                            if (cLb[covCols[k]] > 0.5) have++;
                        }
                        while (have < coverReq[ci]) {
                            int bestJ = -1;
                            double bestV = -1.0;
                            for (int k = 0; k < covCols.length; k++) {
                                int j = covCols[k];
                                int pIdx = varToPart[j];
                                if (!partDone[pIdx] && cUb[j] > 0.5 && xLp[j] > bestV) {
                                    bestV = xLp[j];
                                    bestJ = j;
                                }
                            }
                            if (bestJ < 0) {
                                ok2 = false;
                                break;
                            }
                            int pIdx = varToPart[bestJ];
                            int[] pCols = presolved.rowColIdx[partRows[pIdx]];
                            for (int q = 0; q < pCols.length; q++) {
                                double v = (pCols[q] == bestJ) ? 1.0 : 0.0;
                                cLb[pCols[q]] = v;
                                cUb[pCols[q]] = v;
                            }
                            partDone[pIdx] = true;
                            have++;
                        }
                    }

                    // Assign remaining unassigned partitioning rows by highest xLp
                    for (int p = 0; p < partCount && ok2; p++) {
                        if (partDone[p]) continue;
                        int[] cols = presolved.rowColIdx[partRows[p]];
                        int bestCol = -1;
                        double bestVal = -1.0;
                        for (int k = 0; k < cols.length; k++) {
                            int j = cols[k];
                            if (cUb[j] > 0.5 && xLp[j] > bestVal) {
                                bestVal = xLp[j];
                                bestCol = j;
                            }
                        }
                        if (bestCol < 0) {
                            ok2 = false;
                            break;
                        }
                        for (int k = 0; k < cols.length; k++) {
                            double v = (cols[k] == bestCol) ? 1.0 : 0.0;
                            cLb[cols[k]] = v;
                            cUb[cols[k]] = v;
                        }
                        partDone[p] = true;
                    }

                    if (ok2) {
                        DualSimplexSolver.LpResult res2 = solver.warmStartSolve(snap, cLb, cUb, 500, false);
                        stats.simplexIterations.addAndGet(res2.iterations);
                        if (res2.status != DualSimplexSolver.LpStatus.OPTIMAL && solver.getNumRows() > presolved.numRows) {
                            // Retry on cut-free presolved LP (e.g. if Orbitope/symmetry cuts rejected a valid original assignment)
                            DualSimplexSolver cleanSolver = new DualSimplexSolver(presolved, config);
                            res2 = cleanSolver.warmStartSolve(null, cLb, cUb, 500, false);
                            stats.simplexIterations.addAndGet(res2.iterations);
                        }
                        if (res2.status == DualSimplexSolver.LpStatus.OPTIMAL && res2.primalValues != null) {
                            double[] origCand = map.unmapSolution(res2.primalValues);
                            original.snapIntegers(origCand);
                            if (original.verifyFeasibility(origCand, config)) {
                                sol = origCand;
                            } else {
                                sol = tryRounding(presolved, original, map, res2.primalValues, cLb, cUb, config);
                            }
                        }
                    }
                }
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

        // Precompute normalized original objective for Objective-Blended Feasibility Pump (FP 2.0)
        double objNorm = 0.0;
        for (int j = 0; j < n; j++) {
            objNorm += presolved.obj[j] * presolved.obj[j];
        }
        objNorm = Math.sqrt(objNorm);
        double alpha = (objNorm > 1e-9) ? 0.5 : 0.0;
        DualSimplexSolver pumpStep = new DualSimplexSolver(pumpModel, config);
        BasisSnapshot lastPumpSnap = null;

        for (int iter = 0; iter < 20; iter++) {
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

            // Detect cycle and perturb both binary and general-integer variables
            boolean sameAsPrev = (iter > 0);
            if (sameAsPrev) {
                for (int j = 0; j < n; j++) {
                    if (presolved.varType[j] != MipModel.VAR_CONTINUOUS
                            && (Double.isNaN(prevRounded[j]) || Math.abs(xRounded[j] - prevRounded[j]) > 0.5)) {
                        sameAsPrev = false;
                        break;
                    }
                }
            }
            if (sameAsPrev) {
                for (int j = 0; j < n; j++) {
                    if (presolved.varType[j] == MipModel.VAR_BINARY && rng.nextDouble() < 0.25) {
                        xRounded[j] = 1.0 - xRounded[j];
                    } else if (presolved.varType[j] == MipModel.VAR_INTEGER && rng.nextDouble() < 0.20) {
                        double delta = rng.nextBoolean() ? 1.0 : -1.0;
                        xRounded[j] = clamp(xRounded[j] + delta, presolved.lb[j], presolved.ub[j]);
                    }
                }
            }
            System.arraycopy(xRounded, 0, prevRounded, 0, n);

            // Set objective-blended L1 distance towards xRounded on binary AND general-integer vars
            double oneMinusAlpha = 1.0 - alpha;
            for (int j = 0; j < n; j++) {
                double l1 = 0.0;
                if (presolved.varType[j] == MipModel.VAR_BINARY) {
                    l1 = (xRounded[j] < 0.5) ? 1.0 : -1.0;
                } else if (presolved.varType[j] == MipModel.VAR_INTEGER) {
                    if (xRounded[j] <= presolved.lb[j] + 0.5) {
                        l1 = 1.0;
                    } else if (xRounded[j] >= presolved.ub[j] - 0.5) {
                        l1 = -1.0;
                    } else {
                        l1 = (xCur[j] >= xRounded[j]) ? 1.0 : -1.0;
                    }
                }
                double oTerm = (alpha > 1e-6) ? (alpha * presolved.obj[j] / objNorm) : 0.0;
                pumpModel.obj[j] = oneMinusAlpha * l1 + oTerm;
            }
            alpha *= 0.78;
            if (alpha < 0.02) alpha = 0.0;

            pumpStep.updateObjective(pumpModel.obj);
            DualSimplexSolver.LpResult res = (lastPumpSnap == null)
                    ? pumpStep.solveInitial(500)
                    : pumpStep.warmStartSolve(lastPumpSnap, presolved.lb, presolved.ub, 500, false);
            if (res.status != DualSimplexSolver.LpStatus.OPTIMAL || res.primalValues == null) {
                if (lastPumpSnap != null) {
                    lastPumpSnap = null;
                    res = pumpStep.solveInitial(500);
                }
                if (res.status != DualSimplexSolver.LpStatus.OPTIMAL || res.primalValues == null) {
                    break;
                }
            }
            lastPumpSnap = res.basis;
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
            MipModel presolvedModel,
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

        // If incumbentOrig violates any added root cut (e.g. non-lex incumbent vs orbitope cuts),
        // fall back to presolvedModel so RINS doesn't start infeasible.
        MipModel baseModel = treeModel;
        if (presolvedModel != null && treeModel.numRows > presolvedModel.numRows) {
            double[] incPresolved = new double[n];
            for (int j = 0; j < n; j++) {
                int oi = postMap.presolvedToOrig[j];
                incPresolved[j] = (oi >= 0 && oi < incumbentOrig.length) ? incumbentOrig[oi] : 0.0;
            }
            for (int i = presolvedModel.numRows; i < treeModel.numRows; i++) {
                int[] cols = treeModel.rowColIdx[i];
                double[] vals = treeModel.rowVal[i];
                double act = 0.0;
                for (int k = 0; k < cols.length; k++) {
                    act += vals[k] * incPresolved[cols[k]];
                }
                if (!Double.isInfinite(treeModel.rowRhs[i])
                        && act > treeModel.rowRhs[i] + config.feasCheckTol * (1.0 + Math.abs(treeModel.rowRhs[i]))) {
                    baseModel = presolvedModel;
                    break;
                }
            }
        }

        double[] rinsLb = treeModel.copyLb();
        double[] rinsUb = treeModel.copyUb();
        int totalInts = 0;
        int fixedInts = 0;

        for (int j = 0; j < n; j++) {
            if (baseModel.varType[j] == MipModel.VAR_CONTINUOUS || baseModel.isSemicont[j]) {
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
                    n, baseModel.numRows, baseModel.maximize, baseModel.obj, baseModel.objOffset,
                    rinsLb, rinsUb, baseModel.varType,
                    baseModel.isSemicont, baseModel.semiLower, baseModel.semiUpper,
                    baseModel.varNames, baseModel.rowColIdx, baseModel.rowVal,
                    baseModel.rowLhs, baseModel.rowRhs, baseModel.sosConstraints);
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
        } catch (Exception ignored) {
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
