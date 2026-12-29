package org.ssclab.pl.milp2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Canonical internal MILP model.
 * Internally always represents a minimization problem:
 *   min  c^T x + objOffset
 *   s.t. rowLhs[i] <= sum_k rowVal[i][k] * x[rowColIdx[i][k]] <= rowRhs[i]
 *        lb[j] <= x[j] <= ub[j]
 * plus integrality, semicontinuity, and SOS1/SOS2 constraints.
 */
public final class MipModel {

    public static final byte VAR_CONTINUOUS = 0;
    public static final byte VAR_INTEGER = 1;
    public static final byte VAR_BINARY = 2;

    public static final int SOS_TYPE_1 = 1;
    public static final int SOS_TYPE_2 = 2;

    public static final class SosConstraint {
        public final int type; // SOS_TYPE_1 or SOS_TYPE_2
        public final boolean forced;
        public final boolean binary;
        public final int[] varIndices;

        public SosConstraint(int type, boolean forced, boolean binary, int[] varIndices) {
            this.type = type;
            this.forced = forced;
            this.binary = binary;
            this.varIndices = varIndices;
        }
    }

    public final int numVars;
    public final int numRows;
    public final boolean maximize;

    public final double[] obj;
    public final double objOffset;

    public final double[] lb;
    public final double[] ub;
    public final byte[] varType;

    public final boolean[] isSemicont;
    public final double[] semiLower;
    public final double[] semiUpper;

    public final String[] varNames;

    public final int[][] rowColIdx;
    public final double[][] rowVal;
    public final double[] rowLhs;
    public final double[] rowRhs;

    public final List<SosConstraint> sosConstraints;

    private volatile int[] cachedUpLocks;
    private volatile int[] cachedDownLocks;
    private int[][] cachedColRows;
    private int cachedColRowsMaxRows = -1;
    private int cachedColRowsMaxLen = -1;

    public MipModel(
            int numVars,
            int numRows,
            boolean maximize,
            double[] obj,
            double objOffset,
            double[] lb,
            double[] ub,
            byte[] varType,
            boolean[] isSemicont,
            double[] semiLower,
            double[] semiUpper,
            String[] varNames,
            int[][] rowColIdx,
            double[][] rowVal,
            double[] rowLhs,
            double[] rowRhs,
            List<SosConstraint> sosConstraints) {
        this.numVars = numVars;
        this.numRows = numRows;
        this.maximize = maximize;
        this.obj = obj;
        this.objOffset = objOffset;
        this.lb = lb;
        this.ub = ub;
        this.varType = varType;
        this.isSemicont = isSemicont;
        this.semiLower = semiLower;
        this.semiUpper = semiUpper;
        this.varNames = varNames;
        this.rowColIdx = rowColIdx;
        this.rowVal = rowVal;
        this.rowLhs = rowLhs;
        this.rowRhs = rowRhs;
        this.sosConstraints = sosConstraints == null
                ? Collections.<SosConstraint>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(sosConstraints));
    }

    /**
     * Evaluates the objective value in the original sense (max or min) for solution vector x.
     */
    public double evaluateOriginalObjective(double[] x) {
        double val = objOffset;
        for (int j = 0; j < numVars; j++) {
            double cj = obj[j];
            if (cj != 0.0) {
                val += cj * x[j];
            }
        }
        return maximize ? -val : val;
    }

    /**
     * Converts an internal minimization objective value to the original objective sense.
     */
    public double toOriginalObjective(double internalObj) {
        if (Double.isInfinite(internalObj) || Double.isNaN(internalObj)) {
            return internalObj;
        }
        return maximize ? -internalObj : internalObj;
    }

    /**
     * Converts an original-sense objective value to internal minimization sense.
     */
    public double toInternalObjective(double originalObj) {
        if (Double.isInfinite(originalObj) || Double.isNaN(originalObj)) {
            return originalObj;
        }
        return maximize ? -originalObj : originalObj;
    }

    public boolean hasIntegerOrBinaryVars() {
        for (int j = 0; j < numVars; j++) {
            if (varType[j] != VAR_CONTINUOUS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if the objective value is guaranteed to be an exact integer for every
     * integer-feasible solution: either all nonzero objective variables are directly
     * integer/binary with integer coefficients, or continuous objective variables are
     * provably implied-integer via all-integer equality constraints with unit coefficient.
     */
    public boolean hasPureIntegerObjective() {
        if (Math.abs(objOffset - Math.rint(objOffset)) > 1e-12) {
            return false;
        }
        boolean hasContInObj = false;
        for (int j = 0; j < numVars; j++) {
            double cj = obj[j];
            if (Math.abs(cj) > 1e-12) {
                if (Math.abs(cj - Math.rint(cj)) > 1e-12) {
                    return false;
                }
                if (varType[j] == VAR_CONTINUOUS) {
                    hasContInObj = true;
                }
            }
        }
        if (!hasContInObj) {
            return true;
        }
        // Detect implied-integer continuous variables from equality rows:
        // (+/-1)*s + sum(int_coeff * int_var) = int_rhs => s must be integer.
        boolean[] impliedInt = new boolean[numVars];
        for (int j = 0; j < numVars; j++) {
            impliedInt[j] = (varType[j] != VAR_CONTINUOUS) && !isSemicont[j];
        }
        for (int pass = 0; pass < 2; pass++) {
            boolean changed = false;
            for (int i = 0; i < numRows; i++) {
                double lhs = rowLhs[i];
                double rhs = rowRhs[i];
                if (Double.isInfinite(lhs) || Double.isInfinite(rhs) || Math.abs(rhs - lhs) > 1e-12) {
                    continue;
                }
                if (Math.abs(rhs - Math.rint(rhs)) > 1e-12) {
                    continue;
                }
                int[] cols = rowColIdx[i];
                double[] vals = rowVal[i];
                int singleCont = -1;
                double singleContCoeff = 0.0;
                boolean valid = true;
                for (int k = 0; k < cols.length; k++) {
                    int col = cols[k];
                    double v = vals[k];
                    if (Math.abs(v - Math.rint(v)) > 1e-12) {
                        valid = false;
                        break;
                    }
                    if (!impliedInt[col]) {
                        if (singleCont >= 0 || isSemicont[col]) {
                            valid = false;
                            break;
                        }
                        singleCont = col;
                        singleContCoeff = v;
                    }
                }
                if (valid && singleCont >= 0 && Math.abs(Math.abs(singleContCoeff) - 1.0) <= 1e-12) {
                    impliedInt[singleCont] = true;
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
        for (int j = 0; j < numVars; j++) {
            if (Math.abs(obj[j]) > 1e-12 && !impliedInt[j]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Snaps integer and binary variables to their nearest integer values in-place.
     */
    public void snapIntegers(double[] x) {
        for (int j = 0; j < numVars; j++) {
            if (varType[j] != VAR_CONTINUOUS) {
                x[j] = Math.rint(x[j]);
                if (x[j] == -0.0) {
                    x[j] = 0.0;
                }
            }
            if (isSemicont[j] && Math.abs(x[j]) <= 1e-12) {
                x[j] = 0.0;
            }
        }
    }

    /**
     * Fast O(n) discrete feasibility check (integrality & semicontinuity only, breaking on first violation)
     * to avoid unmapping and full original-model row verification at fractional B&C nodes.
     */
    public boolean isDiscreteFeasible(double[] x, SolverConfig cfg) {
        if (x == null || x.length < numVars) {
            return false;
        }
        double iTol = cfg.intTol;
        double pTol = cfg.primalTol;
        for (int j = 0; j < numVars; j++) {
            byte vt = varType[j];
            double v = x[j];
            if (vt == VAR_BINARY) {
                if (Math.abs(v) > iTol && Math.abs(v - 1.0) > iTol) {
                    return false;
                }
            } else if (vt == VAR_INTEGER) {
                if (Math.abs(v - Math.rint(v)) > iTol) {
                    return false;
                }
            }
            if (isSemicont[j]) {
                if (v > pTol && v < semiLower[j] - pTol) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Precomputes and caches variable up/down constraint locks once for lock-guided rounding.
     */
    public synchronized void ensureLocksComputed() {
        if (cachedUpLocks != null) {
            return;
        }
        int[] up = new int[numVars];
        int[] dn = new int[numVars];
        for (int i = 0; i < numRows; i++) {
            boolean hasL = !Double.isInfinite(rowLhs[i]);
            boolean hasR = !Double.isInfinite(rowRhs[i]);
            int[] cols = rowColIdx[i];
            double[] vals = rowVal[i];
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                double a = vals[k];
                if (hasR) {
                    if (a > 0.0) up[j]++; else if (a < 0.0) dn[j]++;
                }
                if (hasL) {
                    if (a > 0.0) dn[j]++; else if (a < 0.0) up[j]++;
                }
            }
        }
        this.cachedDownLocks = dn;
        this.cachedUpLocks = up;
    }

    public int[] getUpLocks() {
        if (cachedUpLocks == null) {
            ensureLocksComputed();
        }
        return cachedUpLocks;
    }

    public int[] getDownLocks() {
        if (cachedDownLocks == null) {
            ensureLocksComputed();
        }
        return cachedDownLocks;
    }

    /**
     * Precomputes sparse column -> incident rows index (limited to rows with <= maxRowLen nonzeros)
     * for fast O(deg) local bound propagation at Branch-and-Cut nodes.
     */
    public synchronized int[][] getColRowsForPropagation(int maxRowsToIndex, int maxRowLen) {
        int mLimit = Math.min(numRows, maxRowsToIndex);
        if (cachedColRows != null && cachedColRowsMaxRows == mLimit && cachedColRowsMaxLen == maxRowLen) {
            return cachedColRows;
        }
        int[] counts = new int[numVars];
        for (int i = 0; i < mLimit; i++) {
            int[] cols = rowColIdx[i];
            if (cols.length < 2 || cols.length > maxRowLen) {
                continue;
            }
            for (int k = 0; k < cols.length; k++) {
                counts[cols[k]]++;
            }
        }
        int[][] cr = new int[numVars][];
        for (int j = 0; j < numVars; j++) {
            cr[j] = (counts[j] > 0) ? new int[counts[j]] : new int[0];
            counts[j] = 0;
        }
        for (int i = 0; i < mLimit; i++) {
            int[] cols = rowColIdx[i];
            if (cols.length < 2 || cols.length > maxRowLen) {
                continue;
            }
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                cr[j][counts[j]++] = i;
            }
        }
        this.cachedColRows = cr;
        this.cachedColRowsMaxRows = mLimit;
        this.cachedColRowsMaxLen = maxRowLen;
        return cr;
    }

    /**
     * Strictly verifies feasibility of x against variable bounds, linear rows, integrality,
     * semicontinuity, and SOS1/SOS2 constraints.
     */
    public boolean verifyFeasibility(double[] x, SolverConfig cfg) {
        if (x == null || x.length < numVars) {
            return false;
        }
        double pTol = cfg.feasCheckTol;
        double iTol = cfg.intTol;

        for (int j = 0; j < numVars; j++) {
            double v = x[j];
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                return false;
            }
            if (isSemicont[j]) {
                // Semicontinuous: either x == 0 or semiLower <= x <= semiUpper
                boolean atZero = Math.abs(v) <= pTol;
                boolean inInterval = v >= semiLower[j] - pTol && v <= semiUpper[j] + pTol;
                if (!atZero && !inInterval) {
                    return false;
                }
            } else {
                if (v < lb[j] - pTol || v > ub[j] + pTol) {
                    return false;
                }
            }
            if (varType[j] == VAR_BINARY) {
                if (Math.abs(v) > iTol && Math.abs(v - 1.0) > iTol) {
                    return false;
                }
            } else if (varType[j] == VAR_INTEGER) {
                if (Math.abs(v - Math.rint(v)) > iTol) {
                    return false;
                }
            }
        }

        for (int i = 0; i < numRows; i++) {
            int[] cols = rowColIdx[i];
            double[] vals = rowVal[i];
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                act += vals[k] * x[cols[k]];
            }
            double scale = Math.max(1.0, Math.max(Math.abs(rowLhs[i]) < 1e300 ? Math.abs(rowLhs[i]) : 0.0,
                    Math.abs(rowRhs[i]) < 1e300 ? Math.abs(rowRhs[i]) : 0.0));
            double tol = pTol * scale;
            if (!Double.isInfinite(rowLhs[i]) && act < rowLhs[i] - tol) {
                return false;
            }
            if (!Double.isInfinite(rowRhs[i]) && act > rowRhs[i] + tol) {
                return false;
            }
        }

        for (int g = 0; g < sosConstraints.size(); g++) {
            SosConstraint sos = sosConstraints.get(g);
            if (!verifySos(sos, x, pTol, iTol)) {
                return false;
            }
        }
        return true;
    }

    private boolean verifySos(SosConstraint sos, double[] x, double pTol, double iTol) {
        int[] idx = sos.varIndices;
        int nzCount = 0;
        int firstNz = -1;
        int lastNz = -1;
        double sum = 0.0;
        for (int k = 0; k < idx.length; k++) {
            double v = x[idx[k]];
            if (sos.binary) {
                if (Math.abs(v) > iTol && Math.abs(v - 1.0) > iTol) {
                    return false;
                }
            }
            sum += v;
            if (Math.abs(v) > pTol) {
                nzCount++;
                if (firstNz < 0) {
                    firstNz = k;
                }
                lastNz = k;
            }
        }
        if (sos.type == SOS_TYPE_1) {
            if (nzCount > 1) {
                return false;
            }
            if (sos.forced && Math.abs(sum - 1.0) > pTol) {
                return false;
            }
        } else {
            if (nzCount > 2 || (nzCount == 2 && (lastNz - firstNz) > 1)) {
                return false;
            }
            if (sos.forced && Math.abs(sum - 2.0) > pTol) {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds a SparseMatrix representing this MipModel (ensuring at least 1 row).
     */
    public SparseMatrix toSparseMatrix() {
        int m = Math.max(1, numRows);
        int[][] rCols;
        double[][] rVals;
        if (numRows == 0) {
            rCols = new int[][] { new int[0] };
            rVals = new double[][] { new double[0] };
        } else {
            rCols = rowColIdx;
            rVals = rowVal;
        }
        return new SparseMatrix(numVars, m, rCols, rVals);
    }

    public double[] copyLb() {
        return Arrays.copyOf(lb, numVars);
    }

    public double[] copyUb() {
        return Arrays.copyOf(ub, numVars);
    }
}
