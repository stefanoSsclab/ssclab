package org.ssclab.pl.milp2;

import java.util.Arrays;

import org.ssclab.pl.milp.SolutionType;

/**
 * Pure continuous Linear Programming (LP) solver built on the modern
 * bounded-variable Revised Dual Simplex engine ({@link DualSimplexSolver}),
 * {@link SparseLU}, {@link Presolver}, and optional Ruiz equilibration scaling.
 */
public final class LpSolver {

    public static final class LpOutcome {
        public final SolutionType status;
        public final double[] solutionValues;
        public final double[] dualValues;
        public final double[] reducedCosts;
        public final int iterations;
        public final double meanError;
        public final double maxError;
        public final boolean scaled;
        public final SolverStats stats;

        public LpOutcome(
                SolutionType status,
                double[] solutionValues,
                int iterations,
                double meanError,
                double maxError,
                boolean scaled,
                SolverStats stats) {
            this(status, solutionValues, null, null, iterations, meanError, maxError, scaled, stats);
        }

        public LpOutcome(
                SolutionType status,
                double[] solutionValues,
                double[] dualValues,
                double[] reducedCosts,
                int iterations,
                double meanError,
                double maxError,
                boolean scaled,
                SolverStats stats) {
            this.status = status;
            this.solutionValues = solutionValues;
            this.dualValues = dualValues;
            this.reducedCosts = reducedCosts;
            this.iterations = iterations;
            this.meanError = meanError;
            this.maxError = maxError;
            this.scaled = scaled;
            this.stats = stats;
        }
    }

    private final MipModel originalModel;
    private final SolverConfig config;
    private final SolverStats stats;

    public LpSolver(MipModel originalModel, SolverConfig config) {
        this.originalModel = originalModel;
        this.config = config;
        this.stats = new SolverStats();
    }

    public LpOutcome solve() {
        long totalStart = System.nanoTime();
        try {
            return solveInternal();
        } finally {
            stats.totalTimeNanos = System.nanoTime() - totalStart;
        }
    }

    private LpOutcome solveInternal() {
        MipModel pModel = originalModel;
        Presolver.PostsolveMap postMap = identityPostsolveMap(originalModel.numVars, originalModel.numRows);

        if (config.enablePresolve) {
            Presolver.PresolveResult pres = Presolver.presolve(originalModel, config, stats);
            if (pres.infeasible) {
                return new LpOutcome(SolutionType.VUOTUM, null, 0, 0.0, 0.0, false, stats);
            }
            pModel = pres.presolvedModel;
            postMap = pres.postsolveMap;

            if (pModel.numVars == 0) {
                double[] origX = postMap.unmapSolution(new double[0]);
                double[] resErr = computeOriginalResiduals(originalModel, origX);
                if (originalModel.verifyFeasibility(origX, config)) {
                    if (config.justTakeFeasible) {
                        stats.recordResidual(resErr[1], 0.0);
                        double obj = originalModel.evaluateOriginalObjective(origX);
                        stats.incumbentObj = obj;
                        stats.rootRelaxedObj = obj;
                        return new LpOutcome(SolutionType.FEASIBLE, origX, null, null, 0, resErr[0], resErr[1], false, stats);
                    }
                    double[] zeroY = new double[originalModel.numRows];
                    double[] origR = computeOriginalReducedCosts(originalModel, zeroY);
                    if (verifyOriginalDual(originalModel, origX, zeroY, origR, config)) {
                        stats.recordResidual(resErr[1], 0.0);
                        double obj = originalModel.evaluateOriginalObjective(origX);
                        stats.incumbentObj = obj;
                        stats.rootRelaxedObj = obj;
                        return new LpOutcome(SolutionType.OPTIMUM, origX, zeroY, origR, 0, resErr[0], resErr[1], false, stats);
                    }
                    // Presolve fixed all variables via active constraints: solve original model directly for exact duals
                    pModel = originalModel;
                    postMap = identityPostsolveMap(originalModel.numVars, originalModel.numRows);
                } else {
                    return new LpOutcome(SolutionType.VUOTUM, null, 0, 0.0, 0.0, false, stats);
                }
            }
        } else {
            stats.presolveRowsBefore = originalModel.numRows;
            stats.presolveColsBefore = originalModel.numVars;
            stats.presolveRowsAfter = originalModel.numRows;
            stats.presolveColsAfter = originalModel.numVars;
        }

        // Check if Ruiz equilibration scaling is warranted by coefficient dynamism
        RuizScaling scaling = computeRuizScaling(pModel);
        boolean usedScaling = (scaling != null);
        MipModel solveModel = usedScaling ? scaling.scaledModel : pModel;

        LpOutcome outcome = runDualAndValidate(solveModel, scaling, postMap, usedScaling);

        // Numerical safety fallback 1: if scaled solve hit error or excessive residual, retry unscaled presolved model
        if (usedScaling && needsFallback(outcome)) {
            outcome = runDualAndValidate(pModel, null, postMap, false);
        }

        // Numerical safety fallback 2: if presolved solve failed primal or dual validation, retry original model directly
        if (pModel != originalModel && (needsFallback(outcome) || needsDualFallback(outcome))) {
            Presolver.PostsolveMap idMap = identityPostsolveMap(originalModel.numVars, originalModel.numRows);
            RuizScaling origScaling = computeRuizScaling(originalModel);
            if (origScaling != null) {
                outcome = runDualAndValidate(origScaling.scaledModel, origScaling, idMap, true);
                if (needsFallback(outcome) || needsDualFallback(outcome)) {
                    outcome = runDualAndValidate(originalModel, null, idMap, false);
                }
            } else {
                outcome = runDualAndValidate(originalModel, null, idMap, false);
            }
        }

        return outcome;
    }

    private LpOutcome runDualAndValidate(
            MipModel solveModel,
            RuizScaling scaling,
            Presolver.PostsolveMap postMap,
            boolean scaled) {

        DualSimplexSolver solver = new DualSimplexSolver(solveModel, config);
        long tLp = System.nanoTime();
        DualSimplexSolver.LpResult lpRes = config.justTakeFeasible
                ? solver.solveFeasibleOnly(config.maxLpIterations)
                : solver.solveInitial(config.maxLpIterations);
        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
        stats.lpSolves.incrementAndGet();
        stats.simplexIterations.addAndGet(lpRes.iterations);

        int totalIters = (int) Math.min(Integer.MAX_VALUE, stats.simplexIterations.get());

        if (lpRes.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
            return new LpOutcome(SolutionType.VUOTUM, null, totalIters, 0.0, 0.0, scaled, stats);
        }
        if (lpRes.status == DualSimplexSolver.LpStatus.UNBOUNDED) {
            return new LpOutcome(SolutionType.ILLIMITATUM, null, totalIters, 0.0, 0.0, scaled, stats);
        }
        if (lpRes.status == DualSimplexSolver.LpStatus.ITERATION_LIMIT) {
            return new LpOutcome(SolutionType.MAX_ITERATIUM, null, totalIters, 0.0, 0.0, scaled, stats);
        }
        if (lpRes.status != DualSimplexSolver.LpStatus.OPTIMAL || lpRes.primalValues == null) {
            return new LpOutcome(SolutionType.VUOTUM, null, totalIters, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, scaled, stats);
        }

        double[] presolvedX = lpRes.primalValues;
        if (scaled && scaling != null) {
            presolvedX = scaling.unscalePrimal(presolvedX);
        }
        double[] origX = postMap.unmapSolution(presolvedX);
        double[] resErr = computeOriginalResiduals(originalModel, origX);
        stats.recordResidual(resErr[1], 0.0);

        double obj = originalModel.evaluateOriginalObjective(origX);
        stats.incumbentObj = obj;
        stats.rootRelaxedObj = obj;

        SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
        double[] origY = null;
        double[] origR = null;
        if (!config.justTakeFeasible && lpRes.dualValues != null) {
            double[] presolvedPi = lpRes.dualValues;
            if (scaled && scaling != null) {
                presolvedPi = scaling.unscaleDual(presolvedPi);
            }
            origY = new double[originalModel.numRows];
            double senseSign = originalModel.maximize ? -1.0 : 1.0;
            if (postMap.presolvedRowToOrig != null) {
                int len = Math.min(presolvedPi.length, postMap.presolvedRowToOrig.length);
                for (int pr = 0; pr < len; pr++) {
                    int or = postMap.presolvedRowToOrig[pr];
                    if (or >= 0 && or < origY.length) {
                        double y = senseSign * presolvedPi[pr];
                        origY[or] = (y == -0.0) ? 0.0 : y;
                    }
                }
            } else {
                int len = Math.min(presolvedPi.length, origY.length);
                for (int i = 0; i < len; i++) {
                    double y = senseSign * presolvedPi[i];
                    origY[i] = (y == -0.0) ? 0.0 : y;
                }
            }
            origR = computeOriginalReducedCosts(originalModel, origY);
        }

        return new LpOutcome(st, origX, origY, origR, totalIters, resErr[0], resErr[1], scaled, stats);
    }

    private boolean needsFallback(LpOutcome outcome) {
        if (outcome.solutionValues == null) {
            return Double.isInfinite(outcome.maxError);
        }
        if (!originalModel.verifyFeasibility(outcome.solutionValues, config)) {
            return true;
        }
        return outcome.maxError > config.feasCheckTol * 10.0;
    }

    private boolean needsDualFallback(LpOutcome outcome) {
        if (config.justTakeFeasible || outcome.status != SolutionType.OPTIMUM) {
            return false;
        }
        if (outcome.solutionValues == null || outcome.dualValues == null || outcome.reducedCosts == null) {
            return true;
        }
        return !verifyOriginalDual(originalModel, outcome.solutionValues, outcome.dualValues, outcome.reducedCosts, config);
    }

    private static double[] computeOriginalReducedCosts(MipModel model, double[] origY) {
        int n = model.numVars;
        int m = model.numRows;
        double[] r = new double[n];
        double senseSign = model.maximize ? -1.0 : 1.0;
        for (int j = 0; j < n; j++) {
            r[j] = senseSign * model.obj[j];
        }
        for (int i = 0; i < m; i++) {
            double yi = origY[i];
            if (yi == 0.0) {
                continue;
            }
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            for (int k = 0; k < cols.length; k++) {
                r[cols[k]] -= yi * vals[k];
            }
        }
        for (int j = 0; j < n; j++) {
            if (Math.abs(r[j]) <= 1e-14 || r[j] == -0.0) {
                r[j] = 0.0;
            }
        }
        return r;
    }

    private static boolean verifyOriginalDual(
            MipModel model, double[] x, double[] y, double[] r, SolverConfig cfg) {
        int m = model.numRows;
        int n = model.numVars;
        double dTol = Math.max(1e-6, cfg.dualTol * 100.0);
        double pTol = Math.max(1e-6, cfg.feasCheckTol * 10.0);
        boolean max = model.maximize;

        double senseSign = max ? -1.0 : 1.0;
        double dualObj = senseSign * model.objOffset;

        for (int i = 0; i < m; i++) {
            double yi = y[i];
            if (!Double.isFinite(yi)) {
                return false;
            }
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                act += vals[k] * x[cols[k]];
            }
            boolean hasLhs = !Double.isInfinite(model.rowLhs[i]);
            boolean hasRhs = !Double.isInfinite(model.rowRhs[i]);
            if (!hasLhs && hasRhs) {
                // LE constraint: a^T x <= b
                if (max ? (yi < -dTol) : (yi > dTol)) {
                    return false;
                }
                if (Math.abs(yi) > dTol && Math.abs(model.rowRhs[i] - act) > pTol * (1.0 + Math.abs(model.rowRhs[i]))) {
                    return false;
                }
                dualObj += model.rowRhs[i] * yi;
            } else if (hasLhs && !hasRhs) {
                // GE constraint: a^T x >= b
                if (max ? (yi > dTol) : (yi < -dTol)) {
                    return false;
                }
                if (Math.abs(yi) > dTol && Math.abs(act - model.rowLhs[i]) > pTol * (1.0 + Math.abs(model.rowLhs[i]))) {
                    return false;
                }
                dualObj += model.rowLhs[i] * yi;
            } else if (hasLhs && hasRhs) {
                if (Math.abs(model.rowRhs[i] - model.rowLhs[i]) <= 1e-12) {
                    // EQ constraint: a^T x == b (y free)
                    dualObj += model.rowRhs[i] * yi;
                } else {
                    // Ranged constraint: lhs <= a^T x <= rhs
                    if (max ? (yi > dTol) : (yi < -dTol)) {
                        if (Math.abs(model.rowRhs[i] - act) > pTol * (1.0 + Math.abs(model.rowRhs[i]))) {
                            return false;
                        }
                        dualObj += model.rowRhs[i] * yi;
                    } else if (max ? (yi < -dTol) : (yi > dTol)) {
                        if (Math.abs(act - model.rowLhs[i]) > pTol * (1.0 + Math.abs(model.rowLhs[i]))) {
                            return false;
                        }
                        dualObj += model.rowLhs[i] * yi;
                    } else {
                        dualObj += act * yi;
                    }
                }
            }
        }

        for (int j = 0; j < n; j++) {
            double rj = r[j];
            if (!Double.isFinite(rj)) {
                return false;
            }
            double xj = x[j];
            double lj = model.lb[j];
            double uj = model.ub[j];
            double cj = senseSign * model.obj[j];
            double rTol = dTol * (1.0 + Math.abs(cj));

            boolean atLb = !Double.isInfinite(lj) && Math.abs(xj - lj) <= pTol * (1.0 + Math.abs(lj));
            boolean atUb = !Double.isInfinite(uj) && Math.abs(xj - uj) <= pTol * (1.0 + Math.abs(uj));

            if (!atLb && !atUb) {
                if (Math.abs(rj) > rTol) {
                    return false;
                }
            } else if (atLb && !atUb) {
                if (max ? (rj > rTol) : (rj < -rTol)) {
                    return false;
                }
            } else if (atUb && !atLb) {
                if (max ? (rj < -rTol) : (rj > rTol)) {
                    return false;
                }
            }
            dualObj += rj * xj;
        }

        double primalObj = model.evaluateOriginalObjective(x);
        double objTol = Math.max(1e-5, dTol * (1.0 + Math.abs(primalObj)));
        return Math.abs(primalObj - dualObj) <= objTol;
    }

    private static Presolver.PostsolveMap identityPostsolveMap(int n, int m) {
        int[] map = new int[n];
        for (int j = 0; j < n; j++) {
            map[j] = j;
        }
        int[] rowMap = new int[m];
        for (int i = 0; i < m; i++) {
            rowMap[i] = i;
        }
        return new Presolver.PostsolveMap(n, n, map, map, new double[n], m, rowMap);
    }

    /**
     * Computes [meanRowResidual, maxResidual] against original rows and variable bounds.
     */
    private static double[] computeOriginalResiduals(MipModel model, double[] x) {
        int m = model.numRows;
        int n = model.numVars;
        double sumRowErr = 0.0;
        double maxErr = 0.0;

        for (int j = 0; j < n; j++) {
            double v = x[j];
            if (!Double.isInfinite(model.lb[j]) && v < model.lb[j]) {
                double e = model.lb[j] - v;
                if (e > maxErr) {
                    maxErr = e;
                }
            }
            if (!Double.isInfinite(model.ub[j]) && v > model.ub[j]) {
                double e = v - model.ub[j];
                if (e > maxErr) {
                    maxErr = e;
                }
            }
        }

        for (int i = 0; i < m; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                act += vals[k] * x[cols[k]];
            }
            double rowErr = 0.0;
            if (!Double.isInfinite(model.rowLhs[i]) && act < model.rowLhs[i]) {
                rowErr = Math.max(rowErr, model.rowLhs[i] - act);
            }
            if (!Double.isInfinite(model.rowRhs[i]) && act > model.rowRhs[i]) {
                rowErr = Math.max(rowErr, act - model.rowRhs[i]);
            }
            sumRowErr += rowErr;
            if (rowErr > maxErr) {
                maxErr = rowErr;
            }
        }

        double meanRowErr = (m > 0) ? (sumRowErr / m) : 0.0;
        return new double[] { meanRowErr, maxErr };
    }

    private static final class RuizScaling {
        final MipModel scaledModel;
        final double[] rowScale;
        final double[] colScale;

        RuizScaling(MipModel scaledModel, double[] rowScale, double[] colScale) {
            this.scaledModel = scaledModel;
            this.rowScale = rowScale;
            this.colScale = colScale;
        }

        double[] unscalePrimal(double[] scaledX) {
            double[] out = new double[scaledX.length];
            for (int j = 0; j < out.length; j++) {
                out[j] = scaledX[j] * colScale[j];
            }
            return out;
        }

        double[] unscaleDual(double[] scaledPi) {
            double[] out = new double[scaledPi.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = scaledPi[i] * rowScale[i];
            }
            return out;
        }
    }

    private static RuizScaling computeRuizScaling(MipModel model) {
        int m = model.numRows;
        int n = model.numVars;
        if (m <= 0 || n <= 0) {
            return null;
        }

        double minAbs = Double.POSITIVE_INFINITY;
        double maxAbs = 0.0;
        for (int i = 0; i < m; i++) {
            double[] vals = model.rowVal[i];
            for (int k = 0; k < vals.length; k++) {
                double av = Math.abs(vals[k]);
                if (av > 0.0) {
                    if (av < minAbs) minAbs = av;
                    if (av > maxAbs) maxAbs = av;
                }
            }
        }
        if (maxAbs == 0.0 || !Double.isFinite(minAbs) || (maxAbs / minAbs) <= 100.0) {
            return null;
        }

        double[] rowScale = new double[m];
        double[] colScale = new double[n];
        Arrays.fill(rowScale, 1.0);
        Arrays.fill(colScale, 1.0);

        double[] colMax = new double[n];
        for (int sweep = 0; sweep < 8; sweep++) {
            for (int i = 0; i < m; i++) {
                int[] cols = model.rowColIdx[i];
                double[] vals = model.rowVal[i];
                double rMax = 0.0;
                double rs = rowScale[i];
                for (int k = 0; k < cols.length; k++) {
                    double av = Math.abs(rs * vals[k] * colScale[cols[k]]);
                    if (av > rMax) {
                        rMax = av;
                    }
                }
                if (rMax > 1e-12) {
                    rowScale[i] = clamp(rs / Math.sqrt(rMax), 1e-8, 1e8);
                }
            }

            Arrays.fill(colMax, 0.0);
            for (int i = 0; i < m; i++) {
                int[] cols = model.rowColIdx[i];
                double[] vals = model.rowVal[i];
                double rs = rowScale[i];
                for (int k = 0; k < cols.length; k++) {
                    int j = cols[k];
                    double av = Math.abs(rs * vals[k] * colScale[j]);
                    if (av > colMax[j]) {
                        colMax[j] = av;
                    }
                }
            }
            for (int j = 0; j < n; j++) {
                if (colMax[j] > 1e-12) {
                    colScale[j] = clamp(colScale[j] / Math.sqrt(colMax[j]), 1e-8, 1e8);
                }
            }
        }

        double[] sObj = new double[n];
        double[] sLb = new double[n];
        double[] sUb = new double[n];
        for (int j = 0; j < n; j++) {
            double cs = colScale[j];
            sObj[j] = model.obj[j] * cs;
            sLb[j] = Double.isInfinite(model.lb[j]) ? model.lb[j] : (model.lb[j] / cs);
            sUb[j] = Double.isInfinite(model.ub[j]) ? model.ub[j] : (model.ub[j] / cs);
        }

        int[][] sRowCols = new int[m][];
        double[][] sRowVals = new double[m][];
        double[] sRowLhs = new double[m];
        double[] sRowRhs = new double[m];
        for (int i = 0; i < m; i++) {
            double rs = rowScale[i];
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            int len = cols.length;
            sRowCols[i] = Arrays.copyOf(cols, len);
            double[] nv = new double[len];
            for (int k = 0; k < len; k++) {
                nv[k] = rs * vals[k] * colScale[cols[k]];
            }
            sRowVals[i] = nv;
            sRowLhs[i] = Double.isInfinite(model.rowLhs[i]) ? model.rowLhs[i] : (model.rowLhs[i] * rs);
            sRowRhs[i] = Double.isInfinite(model.rowRhs[i]) ? model.rowRhs[i] : (model.rowRhs[i] * rs);
        }

        MipModel scaledModel = new MipModel(
                n, m, model.maximize, sObj, model.objOffset,
                sLb, sUb, model.varType,
                model.isSemicont, model.semiLower, model.semiUpper,
                model.varNames, sRowCols, sRowVals, sRowLhs, sRowRhs, model.sosConstraints);
        return new RuizScaling(scaledModel, rowScale, colScale);
    }

    private static double clamp(double v, double lo, double hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }
}
