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
            this.status = status;
            this.solutionValues = solutionValues;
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
        Presolver.PostsolveMap postMap = identityPostsolveMap(originalModel.numVars);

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
                    stats.recordResidual(resErr[1], 0.0);
                    double obj = originalModel.evaluateOriginalObjective(origX);
                    stats.incumbentObj = obj;
                    stats.rootRelaxedObj = obj;
                    SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
                    return new LpOutcome(st, origX, 0, resErr[0], resErr[1], false, stats);
                }
                return new LpOutcome(SolutionType.VUOTUM, null, 0, 0.0, 0.0, false, stats);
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

        // Numerical safety fallback 2: if presolved unscaled solve failed validation/numerics, retry original model directly
        if (pModel != originalModel && needsFallback(outcome)) {
            Presolver.PostsolveMap idMap = identityPostsolveMap(originalModel.numVars);
            outcome = runDualAndValidate(originalModel, null, idMap, false);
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
        return new LpOutcome(st, origX, totalIters, resErr[0], resErr[1], scaled, stats);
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

    private static Presolver.PostsolveMap identityPostsolveMap(int n) {
        int[] map = new int[n];
        for (int j = 0; j < n; j++) {
            map[j] = j;
        }
        return new Presolver.PostsolveMap(n, n, map, map, new double[n]);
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
        final double[] colScale;

        RuizScaling(MipModel scaledModel, double[] colScale) {
            this.scaledModel = scaledModel;
            this.colScale = colScale;
        }

        double[] unscalePrimal(double[] scaledX) {
            double[] out = new double[scaledX.length];
            for (int j = 0; j < out.length; j++) {
                out[j] = scaledX[j] * colScale[j];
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
        return new RuizScaling(scaledModel, colScale);
    }

    private static double clamp(double v, double lo, double hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }
}
