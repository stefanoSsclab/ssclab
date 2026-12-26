package org.ssclab.pl.milp2;

import java.util.Map;

/**
 * Extracts 18 scale-invariant, log-transformed structural and Root-LP features
 * in O(nnz) time immediately after Presolve and presolved Root LP optimization.
 */
public final class FeatureExtractor {

    private static final double EQ_TOL = 1e-9;
    private static final double DUAL_DEG_TOL = 1e-7;

    private FeatureExtractor() {
    }

    public static ModelFeatures extract(
            MipModel originalModel,
            MipModel presolvedModel,
            Presolver.ConflictGraph conflictGraph,
            Map<Integer, Presolver.VubInfo> vubMap,
            DualSimplexSolver.LpResult presolvedRoot,
            SolverConfig config) {

        double[] f = new double[ModelFeatures.NUM_FEATURES];
        if (presolvedModel == null) {
            return new ModelFeatures(f);
        }

        int n = presolvedModel.numVars;
        int m = presolvedModel.numRows;
        int nOrig = (originalModel != null) ? originalModel.numVars : n;
        int mOrig = (originalModel != null) ? originalModel.numRows : m;

        int nBin = 0;
        int nInt = 0;
        for (int j = 0; j < n; j++) {
            byte vt = presolvedModel.varType[j];
            if (vt == MipModel.VAR_BINARY) {
                nBin++;
            } else if (vt == MipModel.VAR_INTEGER) {
                nInt++;
            }
        }

        long nnz = 0L;
        int nEqRows = 0;
        int nSetRows = 0;
        double minAbsA = Double.POSITIVE_INFINITY;
        double maxAbsA = 0.0;

        for (int i = 0; i < m; i++) {
            double lhs = presolvedModel.rowLhs[i];
            double rhs = presolvedModel.rowRhs[i];
            boolean hasL = !Double.isInfinite(lhs);
            boolean hasR = !Double.isInfinite(rhs);
            boolean isEq = hasL && hasR && Math.abs(rhs - lhs) <= EQ_TOL;
            if (isEq) {
                nEqRows++;
            }

            int[] cols = presolvedModel.rowColIdx[i];
            double[] vals = presolvedModel.rowVal[i];
            int len = cols.length;
            nnz += len;

            boolean allBinaryUnit = (len > 0) && (hasL || hasR);
            for (int k = 0; k < len; k++) {
                double a = Math.abs(vals[k]);
                if (a > 0.0) {
                    if (a < minAbsA) {
                        minAbsA = a;
                    }
                    if (a > maxAbsA) {
                        maxAbsA = a;
                    }
                }
                if (allBinaryUnit) {
                    int col = cols[k];
                    if (presolvedModel.varType[col] != MipModel.VAR_BINARY
                            || Math.abs(a - 1.0) > EQ_TOL) {
                        allBinaryUnit = false;
                    }
                }
            }

            if (allBinaryUnit) {
                boolean boundsOk = true;
                if (hasL && (Math.abs(lhs) > len || Math.abs(lhs - Math.rint(lhs)) > EQ_TOL)) {
                    boundsOk = false;
                }
                if (boundsOk && hasR && (Math.abs(rhs) > len || Math.abs(rhs - Math.rint(rhs)) > EQ_TOL)) {
                    boundsOk = false;
                }
                if (boundsOk) {
                    nSetRows++;
                }
            }
        }

        double denomVars = Math.max(1.0, n);
        double denomRows = Math.max(1.0, m);

        // 0..3: size & density
        f[0] = Math.log1p(n);
        f[1] = Math.log1p(m);
        f[2] = nnz / Math.max(1.0, (double) n * (double) m);
        f[3] = Math.log1p(nnz / denomRows);

        // 4..5: presolve reduction ratios
        f[4] = clamp(1.0 - ((double) n / Math.max(1, nOrig)), 0.0, 1.0);
        f[5] = clamp(1.0 - ((double) m / Math.max(1, mOrig)), 0.0, 1.0);

        // 6..7: discrete variable mix
        f[6] = nBin / denomVars;
        f[7] = nInt / denomVars;

        // 8..9: constraint structure
        f[8] = nEqRows / denomRows;
        f[9] = nSetRows / denomRows;

        // 10: coefficient dynamic range (Big-M / flow proxy)
        if (maxAbsA > 0.0 && minAbsA > 0.0 && Double.isFinite(minAbsA) && Double.isFinite(maxAbsA)) {
            f[10] = clamp(Math.log10(maxAbsA / minAbsA), 0.0, 12.0);
        } else {
            f[10] = 0.0;
        }

        // 11..12: VUB & conflict graph densities
        f[11] = (vubMap == null ? 0.0 : (double) vubMap.size()) / denomVars;
        double conflictEdges = (conflictGraph == null) ? 0.0 : (double) conflictGraph.getEdgeCount();
        f[12] = Math.log1p(conflictEdges / Math.max(1.0, nBin));

        // 13..16: Root LP fractionality, iteration effort, and dual degeneracy
        int nDiscrete = nBin + nInt;
        double intTol = (config != null) ? config.intTol : 1e-8;
        int nFrac = 0;
        double sumMinFrac = 0.0;

        if (presolvedRoot != null && presolvedRoot.primalValues != null && presolvedRoot.primalValues.length >= n) {
            double[] x = presolvedRoot.primalValues;
            for (int j = 0; j < n; j++) {
                if (presolvedModel.varType[j] == MipModel.VAR_CONTINUOUS) {
                    continue;
                }
                double v = x[j];
                if (!Double.isFinite(v)) {
                    continue;
                }
                double frac = v - Math.floor(v);
                if (frac > intTol && frac < 1.0 - intTol) {
                    nFrac++;
                    sumMinFrac += Math.min(frac, 1.0 - frac);
                }
            }
        }
        f[13] = (double) nFrac / Math.max(1, nDiscrete);
        f[14] = (nFrac > 0) ? (sumMinFrac / nFrac) : 0.0;

        int lpIters = (presolvedRoot != null) ? Math.max(0, presolvedRoot.iterations) : 0;
        f[15] = Math.log1p(lpIters / denomRows);

        double dualDeg = 0.0;
        if (presolvedRoot != null
                && presolvedRoot.basis != null
                && presolvedRoot.basis.varStatus != null
                && presolvedRoot.reducedCosts != null) {
            byte[] status = presolvedRoot.basis.varStatus;
            double[] rc = presolvedRoot.reducedCosts;
            int limit = Math.min(n, Math.min(status.length, rc.length));
            int nonBasicCount = 0;
            int degCount = 0;
            for (int j = 0; j < limit; j++) {
                byte st = status[j];
                if (st == BasisSnapshot.AT_LOWER
                        || st == BasisSnapshot.AT_UPPER
                        || st == BasisSnapshot.FREE) {
                    nonBasicCount++;
                    if (Math.abs(rc[j]) <= DUAL_DEG_TOL) {
                        degCount++;
                    }
                }
            }
            if (nonBasicCount > 0) {
                dualDeg = (double) degCount / nonBasicCount;
            }
        }
        f[16] = dualDeg;

        // 17: pure integer objective indicator
        f[17] = presolvedModel.hasPureIntegerObjective() ? 1.0 : 0.0;

        for (int i = 0; i < ModelFeatures.NUM_FEATURES; i++) {
            if (!Double.isFinite(f[i])) {
                f[i] = 0.0;
            }
        }
        return new ModelFeatures(f);
    }

    private static double clamp(double val, double lo, double hi) {
        if (val < lo) {
            return lo;
        }
        if (val > hi) {
            return hi;
        }
        return val;
    }
}
