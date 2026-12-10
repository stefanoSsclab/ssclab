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

        // Strategy 2: lock-guided rounding
        int[] upLocks = new int[n];
        int[] downLocks = new int[n];
        for (int i = 0; i < presolved.numRows; i++) {
            boolean hasL = !Double.isInfinite(presolved.rowLhs[i]);
            boolean hasR = !Double.isInfinite(presolved.rowRhs[i]);
            int[] cols = presolved.rowColIdx[i];
            double[] vals = presolved.rowVal[i];
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                double a = vals[k];
                if (hasR) {
                    if (a > 0) upLocks[j]++; else if (a < 0) downLocks[j]++;
                }
                if (hasL) {
                    if (a > 0) downLocks[j]++; else if (a < 0) upLocks[j]++;
                }
            }
        }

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

        int maxDepth = Math.min(35, n + 5);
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

            if (presolved.isSemicont[bestVar] && curX[bestVar] < presolved.semiLower[bestVar] - config.primalTol) {
                if (curX[bestVar] < 0.5 * presolved.semiLower[bestVar]) {
                    dLb[bestVar] = 0.0;
                    dUb[bestVar] = 0.0;
                } else {
                    dLb[bestVar] = Math.max(dLb[bestVar], presolved.semiLower[bestVar]);
                }
            } else {
                double target = clamp(Math.rint(curX[bestVar]), dLb[bestVar], dUb[bestVar]);
                dLb[bestVar] = target;
                dUb[bestVar] = target;
            }

            DualSimplexSolver.LpResult res = solver.warmStartSolve(curSnap, dLb, dUb, 250, true);
            stats.simplexIterations.addAndGet(res.iterations);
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
     * Lightweight Feasibility Pump at the root node if no incumbent has been found yet.
     */
    public static double[] tryFeasibilityPump(
            MipModel presolved,
            MipModel original,
            Presolver.PostsolveMap map,
            double[] xLp,
            SolverConfig config) {

        int n = presolved.numVars;
        if (n == 0 || n > 600 || xLp == null) {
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
