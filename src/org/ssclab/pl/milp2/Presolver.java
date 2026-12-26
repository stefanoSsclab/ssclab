package org.ssclab.pl.milp2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MILP Presolver performing bound tightening (FBBT), fixed variable substitution,
 * redundant row removal, binary coefficient tightening, safe dual fixing,
 * lightweight binary probing, Conflict Graph extraction, and VUB detection.
 */
public final class Presolver {

    public static final class PostsolveMap {
        public final int origNumVars;
        public final int presolvedNumVars;
        public final int[] origToPresolved; // -1 if fixed/eliminated
        public final int[] presolvedToOrig;
        public final double[] origFixedValues; // valid when origToPresolved[j] == -1
        public final int origNumRows;
        public final int[] presolvedRowToOrig; // length presolvedNumRows, maps presolved row -> original row index

        public PostsolveMap(int origNumVars, int presolvedNumVars,
                int[] origToPresolved, int[] presolvedToOrig, double[] origFixedValues) {
            this(origNumVars, presolvedNumVars, origToPresolved, presolvedToOrig, origFixedValues, 0, null);
        }

        public PostsolveMap(int origNumVars, int presolvedNumVars,
                int[] origToPresolved, int[] presolvedToOrig, double[] origFixedValues,
                int origNumRows, int[] presolvedRowToOrig) {
            this.origNumVars = origNumVars;
            this.presolvedNumVars = presolvedNumVars;
            this.origToPresolved = origToPresolved;
            this.presolvedToOrig = presolvedToOrig;
            this.origFixedValues = origFixedValues;
            this.origNumRows = origNumRows;
            this.presolvedRowToOrig = presolvedRowToOrig;
        }

        public double[] unmapSolution(double[] presolvedX) {
            double[] origX = new double[origNumVars];
            for (int j = 0; j < origNumVars; j++) {
                int pj = origToPresolved[j];
                origX[j] = (pj >= 0 && presolvedX != null) ? presolvedX[pj] : origFixedValues[j];
            }
            return origX;
        }
    }

    /**
     * Undirected conflict graph among binary variables (and complements).
     * Node id: 2*v for (x_v = 1), 2*v + 1 for (x_v = 0).
     * Backed by a flat primitive int[][] table for zero-boxing O(1) lookup during B&C propagation.
     */
    public static final class ConflictGraph {
        private static final int[] EMPTY = new int[0];

        public final int numVars;
        private final int[][] adj;
        private boolean hasEdges;
        private int edgeCount;

        public ConflictGraph(int numVars) {
            this.numVars = numVars;
            this.adj = new int[Math.max(0, 2 * numVars)][];
        }

        public void addConflict(int litA, int litB) {
            if (litA == litB || litA < 0 || litB < 0 || litA >= adj.length || litB >= adj.length) {
                return;
            }
            boolean addedA = addEdge(litA, litB);
            boolean addedB = addEdge(litB, litA);
            if (addedA || addedB) {
                hasEdges = true;
                edgeCount++;
            }
        }

        private boolean addEdge(int u, int v) {
            int[] cur = adj[u];
            if (cur == null) {
                adj[u] = new int[] { v };
                return true;
            }
            for (int x : cur) {
                if (x == v) {
                    return false;
                }
            }
            if (cur.length >= 64) {
                return false;
            }
            int[] next = Arrays.copyOf(cur, cur.length + 1);
            next[cur.length] = v;
            adj[u] = next;
            return true;
        }

        public int getEdgeCount() {
            return edgeCount;
        }

        public int[] getNeighbors(int lit) {
            if (lit < 0 || lit >= adj.length) {
                return EMPTY;
            }
            int[] res = adj[lit];
            return (res != null) ? res : EMPTY;
        }

        public boolean areConflicting(int litA, int litB) {
            if (litA < 0 || litA >= adj.length) {
                return false;
            }
            int[] nb = adj[litA];
            if (nb == null) {
                return false;
            }
            for (int v : nb) {
                if (v == litB) {
                    return true;
                }
            }
            return false;
        }

        public boolean isEmpty() {
            return !hasEdges;
        }
    }

    /**
     * Variable Upper Bound entry: x_var <= coeff * x_binVar + constant
     */
    public static final class VubInfo {
        public final int binVar;
        public final double coeff;
        public final double constant;

        public VubInfo(int binVar, double coeff, double constant) {
            this.binVar = binVar;
            this.coeff = coeff;
            this.constant = constant;
        }
    }

    public static final class PresolveResult {
        public final boolean infeasible;
        public final MipModel presolvedModel;
        public final PostsolveMap postsolveMap;
        public final ConflictGraph conflictGraph;
        public final Map<Integer, VubInfo> vubMap;

        public PresolveResult(boolean infeasible, MipModel presolvedModel, PostsolveMap postsolveMap,
                ConflictGraph conflictGraph, Map<Integer, VubInfo> vubMap) {
            this.infeasible = infeasible;
            this.presolvedModel = presolvedModel;
            this.postsolveMap = postsolveMap;
            this.conflictGraph = conflictGraph;
            this.vubMap = vubMap;
        }
    }

    public static PresolveResult presolve(MipModel orig, SolverConfig config, SolverStats stats) {
        long t0 = System.nanoTime();
        int n = orig.numVars;
        double pTol = config.primalTol;

        double[] obj = Arrays.copyOf(orig.obj, n);
        double objOffset = orig.objOffset;
        double[] lb = Arrays.copyOf(orig.lb, n);
        double[] ub = Arrays.copyOf(orig.ub, n);
        byte[] varType = Arrays.copyOf(orig.varType, n);
        boolean[] isSemi = Arrays.copyOf(orig.isSemicont, n);
        double[] semiLb = Arrays.copyOf(orig.semiLower, n);
        double[] semiUb = Arrays.copyOf(orig.semiUpper, n);

        boolean[] protectedVar = new boolean[n];
        for (int j = 0; j < n; j++) {
            if (isSemi[j]) {
                protectedVar[j] = true;
            }
        }

        List<int[]> rowColsList = new ArrayList<>();
        List<double[]> rowValsList = new ArrayList<>();
        List<Double> rowLhsList = new ArrayList<>();
        List<Double> rowRhsList = new ArrayList<>();

        for (int i = 0; i < orig.numRows; i++) {
            rowColsList.add(Arrays.copyOf(orig.rowColIdx[i], orig.rowColIdx[i].length));
            rowValsList.add(Arrays.copyOf(orig.rowVal[i], orig.rowVal[i].length));
            rowLhsList.add(orig.rowLhs[i]);
            rowRhsList.add(orig.rowRhs[i]);
        }

        // Linearize forced binary SOS constraints and protect all SOS variables
        for (int g = 0; g < orig.sosConstraints.size(); g++) {
            MipModel.SosConstraint sos = orig.sosConstraints.get(g);
            for (int v : sos.varIndices) {
                protectedVar[v] = true;
                if (sos.forced && sos.binary) {
                    varType[v] = MipModel.VAR_BINARY;
                    lb[v] = Math.max(lb[v], 0.0);
                    ub[v] = Math.min(ub[v], 1.0);
                    if (lb[v] > ub[v] + pTol) {
                        stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);
                        return new PresolveResult(true, null, null, null, null);
                    }
                }
            }
            if (sos.forced && sos.binary) {
                int k = sos.varIndices.length;
                int[] cols = Arrays.copyOf(sos.varIndices, k);
                double[] vals = new double[k];
                Arrays.fill(vals, 1.0);
                double target = (sos.type == MipModel.SOS_TYPE_1) ? 1.0 : 2.0;
                rowColsList.add(cols);
                rowValsList.add(vals);
                rowLhsList.add(target);
                rowRhsList.add(target);
            }
        }

        int m = rowColsList.size();
        int[][] rCols = rowColsList.toArray(new int[m][]);
        double[][] rVals = rowValsList.toArray(new double[m][]);
        double[] rLhs = new double[m];
        double[] rRhs = new double[m];
        boolean[] rowActive = new boolean[m];
        for (int i = 0; i < m; i++) {
            rLhs[i] = rowLhsList.get(i);
            rRhs[i] = rowRhsList.get(i);
            rowActive[i] = true;
        }

        stats.presolveRowsBefore = m;
        stats.presolveColsBefore = n;

        boolean[] colFixed = new boolean[n];
        double[] fixedVal = new double[n];
        int fixedCount = 0;
        int tightenCount = 0;

        for (int pass = 0; pass < 10; pass++) {
            boolean progress = false;

            // 1. Integrality & Semicontinuous bound tightening + fixed variable check
            for (int j = 0; j < n; j++) {
                if (colFixed[j]) {
                    continue;
                }
                if (isSemi[j]) {
                    if (ub[j] < semiLb[j] - 1e-9) {
                        lb[j] = 0.0;
                        ub[j] = 0.0;
                        isSemi[j] = false;
                        protectedVar[j] = false;
                        progress = true;
                    } else if (lb[j] > 1e-9) {
                        double newLb = Math.max(lb[j], semiLb[j]);
                        if (newLb > lb[j] + 1e-9) {
                            lb[j] = newLb;
                            tightenCount++;
                            progress = true;
                        }
                        isSemi[j] = false;
                    }
                }
                if (varType[j] != MipModel.VAR_CONTINUOUS && !isSemi[j]) {
                    if (!Double.isInfinite(lb[j])) {
                        double cl = Math.ceil(lb[j] - 1e-9);
                        if (cl > lb[j] + 1e-12) {
                            lb[j] = cl;
                            tightenCount++;
                            progress = true;
                        }
                    }
                    if (!Double.isInfinite(ub[j])) {
                        double fu = Math.floor(ub[j] + 1e-9);
                        if (fu < ub[j] - 1e-12) {
                            ub[j] = fu;
                            tightenCount++;
                            progress = true;
                        }
                    }
                    if (varType[j] == MipModel.VAR_INTEGER && lb[j] >= -1e-9 && ub[j] <= 1.0 + 1e-9) {
                        varType[j] = MipModel.VAR_BINARY;
                    }
                }
                if (lb[j] > ub[j] + pTol) {
                    stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);
                    return new PresolveResult(true, null, null, null, null);
                }
                if (!protectedVar[j] && !Double.isInfinite(lb[j]) && !Double.isInfinite(ub[j])
                        && Math.abs(ub[j] - lb[j]) <= 1e-9) {
                    double fv = 0.5 * (lb[j] + ub[j]);
                    if (varType[j] != MipModel.VAR_CONTINUOUS) {
                        fv = Math.rint(fv);
                    }
                    colFixed[j] = true;
                    fixedVal[j] = fv;
                    lb[j] = fv;
                    ub[j] = fv;
                    objOffset += obj[j] * fv;
                    obj[j] = 0.0;
                    fixedCount++;
                    progress = true;
                }
            }

            // 2. Substitute fixed vars and process empty/singleton/FBBT rows
            for (int i = 0; i < m; i++) {
                if (!rowActive[i]) {
                    continue;
                }
                int[] cols = rCols[i];
                double[] vals = rVals[i];
                int newLen = 0;
                for (int k = 0; k < cols.length; k++) {
                    int j = cols[k];
                    double a = vals[k];
                    if (Math.abs(a) <= 1e-13) {
                        continue;
                    }
                    if (colFixed[j]) {
                        double delta = a * fixedVal[j];
                        if (!Double.isInfinite(rLhs[i])) {
                            rLhs[i] -= delta;
                        }
                        if (!Double.isInfinite(rRhs[i])) {
                            rRhs[i] -= delta;
                        }
                    } else {
                        cols[newLen] = j;
                        vals[newLen] = a;
                        newLen++;
                    }
                }
                if (newLen != cols.length) {
                    rCols[i] = Arrays.copyOf(cols, newLen);
                    rVals[i] = Arrays.copyOf(vals, newLen);
                    cols = rCols[i];
                    vals = rVals[i];
                }

                // Empty row
                if (newLen == 0) {
                    if ((!Double.isInfinite(rLhs[i]) && 0.0 < rLhs[i] - pTol)
                            || (!Double.isInfinite(rRhs[i]) && 0.0 > rRhs[i] + pTol)) {
                        stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);
                        return new PresolveResult(true, null, null, null, null);
                    }
                    rowActive[i] = false;
                    progress = true;
                    continue;
                }

                // Singleton row
                if (newLen == 1) {
                    int j = cols[0];
                    double a = vals[0];
                    if (!isSemi[j]) {
                        double newLo = lb[j];
                        double newHi = ub[j];
                        if (a > 0.0) {
                            if (!Double.isInfinite(rLhs[i])) {
                                newLo = Math.max(newLo, rLhs[i] / a);
                            }
                            if (!Double.isInfinite(rRhs[i])) {
                                newHi = Math.min(newHi, rRhs[i] / a);
                            }
                        } else {
                            if (!Double.isInfinite(rRhs[i])) {
                                newLo = Math.max(newLo, rRhs[i] / a);
                            }
                            if (!Double.isInfinite(rLhs[i])) {
                                newHi = Math.min(newHi, rLhs[i] / a);
                            }
                        }
                        if (varType[j] != MipModel.VAR_CONTINUOUS) {
                            if (!Double.isInfinite(newLo)) {
                                newLo = Math.ceil(newLo - 1e-9);
                            }
                            if (!Double.isInfinite(newHi)) {
                                newHi = Math.floor(newHi + 1e-9);
                            }
                        }
                        if (newLo > newHi + pTol) {
                            stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);
                            return new PresolveResult(true, null, null, null, null);
                        }
                        if (newLo > lb[j] + 1e-9 || newHi < ub[j] - 1e-9) {
                            lb[j] = newLo;
                            ub[j] = newHi;
                            tightenCount++;
                        }
                        rowActive[i] = false;
                        progress = true;
                        continue;
                    }
                }

                // Activity-based FBBT + redundant row check
                double minAct = 0.0;
                double maxAct = 0.0;
                int infMin = 0;
                int infMax = 0;
                for (int k = 0; k < newLen; k++) {
                    int j = cols[k];
                    double a = vals[k];
                    if (a > 0.0) {
                        if (Double.isInfinite(lb[j])) infMin++; else minAct += a * lb[j];
                        if (Double.isInfinite(ub[j])) infMax++; else maxAct += a * ub[j];
                    } else {
                        if (Double.isInfinite(ub[j])) infMin++; else minAct += a * ub[j];
                        if (Double.isInfinite(lb[j])) infMax++; else maxAct += a * lb[j];
                    }
                }

                if ((infMax == 0 && !Double.isInfinite(rLhs[i]) && maxAct < rLhs[i] - pTol)
                        || (infMin == 0 && !Double.isInfinite(rRhs[i]) && minAct > rRhs[i] + pTol)) {
                    stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);
                    return new PresolveResult(true, null, null, null, null);
                }

                boolean lhsRedundant = Double.isInfinite(rLhs[i]) || (infMin == 0 && minAct >= rLhs[i] - 1e-9);
                boolean rhsRedundant = Double.isInfinite(rRhs[i]) || (infMax == 0 && maxAct <= rRhs[i] + 1e-9);
                if (lhsRedundant && rhsRedundant) {
                    rowActive[i] = false;
                    progress = true;
                    continue;
                }
                if (lhsRedundant && !Double.isInfinite(rLhs[i])) {
                    rLhs[i] = Double.NEGATIVE_INFINITY;
                }
                if (rhsRedundant && !Double.isInfinite(rRhs[i])) {
                    rRhs[i] = Double.POSITIVE_INFINITY;
                }

                // Bound tightening from rRhs (<=)
                if (!Double.isInfinite(rRhs[i]) && infMin <= 1) {
                    for (int k = 0; k < newLen; k++) {
                        int j = cols[k];
                        if (isSemi[j]) {
                            continue;
                        }
                        double a = vals[k];
                        if (a > 1e-12) {
                            double restMin;
                            if (Double.isInfinite(lb[j])) {
                                if (infMin == 1) restMin = minAct; else continue;
                            } else {
                                if (infMin == 0) restMin = minAct - a * lb[j]; else continue;
                            }
                            double newUb = (rRhs[i] - restMin) / a;
                            if (varType[j] != MipModel.VAR_CONTINUOUS) {
                                newUb = Math.floor(newUb + 1e-9);
                            }
                            if (newUb < ub[j] - 1e-7) {
                                ub[j] = newUb;
                                tightenCount++;
                                progress = true;
                            }
                        } else if (a < -1e-12) {
                            double restMin;
                            if (Double.isInfinite(ub[j])) {
                                if (infMin == 1) restMin = minAct; else continue;
                            } else {
                                if (infMin == 0) restMin = minAct - a * ub[j]; else continue;
                            }
                            double newLb = (rRhs[i] - restMin) / a;
                            if (varType[j] != MipModel.VAR_CONTINUOUS) {
                                newLb = Math.ceil(newLb - 1e-9);
                            }
                            if (newLb > lb[j] + 1e-7) {
                                lb[j] = newLb;
                                tightenCount++;
                                progress = true;
                            }
                        }
                    }
                }

                // Bound tightening from rLhs (>=)
                if (!Double.isInfinite(rLhs[i]) && infMax <= 1) {
                    for (int k = 0; k < newLen; k++) {
                        int j = cols[k];
                        if (isSemi[j]) {
                            continue;
                        }
                        double a = vals[k];
                        if (a > 1e-12) {
                            double restMax;
                            if (Double.isInfinite(ub[j])) {
                                if (infMax == 1) restMax = maxAct; else continue;
                            } else {
                                if (infMax == 0) restMax = maxAct - a * ub[j]; else continue;
                            }
                            double newLb = (rLhs[i] - restMax) / a;
                            if (varType[j] != MipModel.VAR_CONTINUOUS) {
                                newLb = Math.ceil(newLb - 1e-9);
                            }
                            if (newLb > lb[j] + 1e-7) {
                                lb[j] = newLb;
                                tightenCount++;
                                progress = true;
                            }
                        } else if (a < -1e-12) {
                            double restMax;
                            if (Double.isInfinite(lb[j])) {
                                if (infMax == 1) restMax = maxAct; else continue;
                            } else {
                                if (infMax == 0) restMax = maxAct - a * lb[j]; else continue;
                            }
                            double newUb = (rLhs[i] - restMax) / a;
                            if (varType[j] != MipModel.VAR_CONTINUOUS) {
                                newUb = Math.floor(newUb + 1e-9);
                            }
                            if (newUb < ub[j] - 1e-7) {
                                ub[j] = newUb;
                                tightenCount++;
                                progress = true;
                            }
                        }
                    }
                }

                // Binary coefficient tightening (Savelsbergh) on pure <= rows (both a > 0 and Big-M a < 0)
                if (Double.isInfinite(rLhs[i]) && !Double.isInfinite(rRhs[i])
                        && infMax == 0 && maxAct > rRhs[i] + 1e-9 && Math.abs(maxAct) < 1e12) {
                    for (int k = 0; k < newLen; k++) {
                        int j = cols[k];
                        if (varType[j] != MipModel.VAR_BINARY || isSemi[j] || lb[j] != 0.0 || ub[j] != 1.0) {
                            continue;
                        }
                        double a = vals[k];
                        if (a > 1e-9 && maxAct - a < rRhs[i] - 1e-7) {
                            double newA = maxAct - rRhs[i];
                            double newRhs = maxAct - a;
                            vals[k] = newA;
                            rRhs[i] = newRhs;
                            maxAct = newRhs + newA;
                            tightenCount++;
                            progress = true;
                        } else if (a < -1e-9 && maxAct + a < rRhs[i] - 1e-7) {
                            // Big-M tightening (e.g. x - M*y <= rhs): when y=1, LHS <= maxAct + a < rhs
                            double safeMax = maxAct + 1e-9 * (1.0 + Math.abs(maxAct));
                            double newA = rRhs[i] - safeMax;
                            if (newA < -1e-9 && newA > a + 1e-7) {
                                vals[k] = newA;
                                tightenCount++;
                                progress = true;
                            }
                        }
                    }
                }

                // Binary coefficient tightening (Savelsbergh) on pure >= rows (both a < 0 and Big-M a > 0)
                if (Double.isInfinite(rRhs[i]) && !Double.isInfinite(rLhs[i])
                        && infMin == 0 && minAct < rLhs[i] - 1e-9 && Math.abs(minAct) < 1e12) {
                    for (int k = 0; k < newLen; k++) {
                        int j = cols[k];
                        if (varType[j] != MipModel.VAR_BINARY || isSemi[j] || lb[j] != 0.0 || ub[j] != 1.0) {
                            continue;
                        }
                        double a = vals[k];
                        if (a < -1e-9 && minAct - a > rLhs[i] + 1e-7) {
                            double newA = minAct - rLhs[i];
                            double newLhs = minAct - a;
                            vals[k] = newA;
                            rLhs[i] = newLhs;
                            minAct = newLhs + newA;
                            tightenCount++;
                            progress = true;
                        } else if (a > 1e-9 && minAct + a > rLhs[i] + 1e-7) {
                            // Big-M tightening (e.g. M*y - x >= lhs): when y=1, LHS >= minAct + a > lhs
                            double safeMin = minAct - 1e-9 * (1.0 + Math.abs(minAct));
                            double newA = rLhs[i] - safeMin;
                            if (newA > 1e-9 && newA < a - 1e-7) {
                                vals[k] = newA;
                                tightenCount++;
                                progress = true;
                            }
                        }
                    }
                }
            }

            // 3. Safe dual fixing (single-direction locking for unprotected vars)
            int[] upLocks = new int[n];
            int[] downLocks = new int[n];
            for (int i = 0; i < m; i++) {
                if (!rowActive[i]) {
                    continue;
                }
                boolean hasLhs = !Double.isInfinite(rLhs[i]);
                boolean hasRhs = !Double.isInfinite(rRhs[i]);
                int[] cols = rCols[i];
                double[] vals = rVals[i];
                for (int k = 0; k < cols.length; k++) {
                    int j = cols[k];
                    double a = vals[k];
                    if (hasRhs) {
                        if (a > 0.0) upLocks[j]++; else if (a < 0.0) downLocks[j]++;
                    }
                    if (hasLhs) {
                        if (a > 0.0) downLocks[j]++; else if (a < 0.0) upLocks[j]++;
                    }
                }
            }
            for (int j = 0; j < n; j++) {
                if (colFixed[j] || protectedVar[j]) {
                    continue;
                }
                if (obj[j] >= -1e-12 && downLocks[j] == 0 && !Double.isInfinite(lb[j])) {
                    colFixed[j] = true;
                    fixedVal[j] = lb[j];
                    ub[j] = lb[j];
                    objOffset += obj[j] * fixedVal[j];
                    obj[j] = 0.0;
                    fixedCount++;
                    progress = true;
                } else if (obj[j] <= 1e-12 && upLocks[j] == 0 && !Double.isInfinite(ub[j])) {
                    colFixed[j] = true;
                    fixedVal[j] = ub[j];
                    lb[j] = ub[j];
                    objOffset += obj[j] * fixedVal[j];
                    obj[j] = 0.0;
                    fixedCount++;
                    progress = true;
                }
            }

            if (!progress) {
                break;
            }
        }

        // Compact remaining non-fixed variables
        int pVars = 0;
        int[] origToPresolved = new int[n];
        int[] tmpPresolvedToOrig = new int[n];
        for (int j = 0; j < n; j++) {
            if (colFixed[j]) {
                origToPresolved[j] = -1;
            } else {
                origToPresolved[j] = pVars;
                tmpPresolvedToOrig[pVars] = j;
                pVars++;
            }
        }
        int[] presolvedToOrig = Arrays.copyOf(tmpPresolvedToOrig, pVars);

        double[] pObj = new double[pVars];
        double[] pLb = new double[pVars];
        double[] pUb = new double[pVars];
        byte[] pType = new byte[pVars];
        boolean[] pSemi = new boolean[pVars];
        double[] pSemiLb = new double[pVars];
        double[] pSemiUb = new double[pVars];
        String[] pNames = new String[pVars];

        for (int pj = 0; pj < pVars; pj++) {
            int oj = presolvedToOrig[pj];
            pObj[pj] = obj[oj];
            pLb[pj] = lb[oj];
            pUb[pj] = ub[oj];
            pType[pj] = varType[oj];
            pSemi[pj] = isSemi[oj];
            pSemiLb[pj] = semiLb[oj];
            pSemiUb[pj] = semiUb[oj];
            pNames[pj] = orig.varNames[oj];
        }

        int pRows = 0;
        for (int i = 0; i < m; i++) {
            if (rowActive[i]) {
                pRows++;
            }
        }
        int[][] pRowCols = new int[pRows][];
        double[][] pRowVals = new double[pRows][];
        double[] pRowLhs = new double[pRows];
        double[] pRowRhs = new double[pRows];
        int[] presolvedRowToOrig = new int[pRows];
        int ri = 0;
        for (int i = 0; i < m; i++) {
            if (!rowActive[i]) {
                continue;
            }
            int[] cols = rCols[i];
            int[] mappedCols = new int[cols.length];
            for (int k = 0; k < cols.length; k++) {
                mappedCols[k] = origToPresolved[cols[k]];
            }
            pRowCols[ri] = mappedCols;
            pRowVals[ri] = rVals[i];
            pRowLhs[ri] = rLhs[i];
            pRowRhs[ri] = rRhs[i];
            presolvedRowToOrig[ri] = i;
            ri++;
        }

        List<MipModel.SosConstraint> pSos = new ArrayList<>();
        for (int g = 0; g < orig.sosConstraints.size(); g++) {
            MipModel.SosConstraint sos = orig.sosConstraints.get(g);
            int[] mapped = new int[sos.varIndices.length];
            for (int k = 0; k < mapped.length; k++) {
                mapped[k] = origToPresolved[sos.varIndices[k]];
            }
            pSos.add(new MipModel.SosConstraint(sos.type, sos.forced, sos.binary, mapped));
        }

        MipModel presolvedModel = new MipModel(
                pVars, pRows, orig.maximize, pObj, objOffset, pLb, pUb, pType,
                pSemi, pSemiLb, pSemiUb, pNames, pRowCols, pRowVals, pRowLhs, pRowRhs, pSos);

        PostsolveMap postMap = new PostsolveMap(n, pVars, origToPresolved, presolvedToOrig, fixedVal, m, presolvedRowToOrig);

        boolean hasBinary = false;
        for (int pj = 0; pj < pVars; pj++) {
            if (presolvedModel.varType[pj] == MipModel.VAR_BINARY) {
                hasBinary = true;
                break;
            }
        }
        ConflictGraph conflictGraph = hasBinary
                ? extractConflicts(presolvedModel, pTol)
                : new ConflictGraph(pVars);
        Map<Integer, VubInfo> vubMap = hasBinary
                ? extractVubs(presolvedModel)
                : Collections.<Integer, VubInfo>emptyMap();

        stats.presolveRowsAfter = pRows;
        stats.presolveColsAfter = pVars;
        stats.presolveFixedVars = fixedCount;
        stats.presolveBoundTightenings = tightenCount;
        stats.presolveTimeNanos.addAndGet(System.nanoTime() - t0);

        return new PresolveResult(false, presolvedModel, postMap, conflictGraph, vubMap);
    }

    private static ConflictGraph extractConflicts(MipModel model, double tol) {
        ConflictGraph cg = new ConflictGraph(model.numVars);
        for (int i = 0; i < model.numRows; i++) {
            if (Double.isInfinite(model.rowRhs[i])) {
                continue;
            }
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 2 || cols.length > 60) {
                continue;
            }
            // Compute min activity
            double minAct = 0.0;
            boolean finiteMin = true;
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                double a = vals[k];
                if (a > 0.0) {
                    if (Double.isInfinite(model.lb[j])) { finiteMin = false; break; }
                    minAct += a * model.lb[j];
                } else {
                    if (Double.isInfinite(model.ub[j])) { finiteMin = false; break; }
                    minAct += a * model.ub[j];
                }
            }
            if (!finiteMin) {
                continue;
            }
            // Check pairs of binary vars
            for (int p = 0; p < cols.length; p++) {
                int j1 = cols[p];
                if (model.varType[j1] != MipModel.VAR_BINARY) {
                    continue;
                }
                double a1 = vals[p];
                for (int q = p + 1; q < cols.length; q++) {
                    int j2 = cols[q];
                    if (model.varType[j2] != MipModel.VAR_BINARY) {
                        continue;
                    }
                    double a2 = vals[q];
                    // Test all 4 combinations (v1, v2) in {0, 1}^2
                    for (int v1 = 0; v1 <= 1; v1++) {
                        double c1 = (a1 > 0.0) ? a1 * (v1 - model.lb[j1]) : a1 * (v1 - model.ub[j1]);
                        for (int v2 = 0; v2 <= 1; v2++) {
                            double c2 = (a2 > 0.0) ? a2 * (v2 - model.lb[j2]) : a2 * (v2 - model.ub[j2]);
                            if (minAct + c1 + c2 > model.rowRhs[i] + tol) {
                                int lit1 = (v1 == 1) ? 2 * j1 : 2 * j1 + 1;
                                int lit2 = (v2 == 1) ? 2 * j2 : 2 * j2 + 1;
                                cg.addConflict(lit1, lit2);
                            }
                        }
                    }
                }
            }
        }
        return cg;
    }

    private static Map<Integer, VubInfo> extractVubs(MipModel model) {
        Map<Integer, VubInfo> vubMap = new HashMap<>();
        for (int i = 0; i < model.numRows; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length != 2) {
                continue;
            }
            int j0 = cols[0];
            int j1 = cols[1];
            double a0 = vals[0];
            double a1 = vals[1];

            int contCol = -1;
            int binCol = -1;
            double aCont = 0.0;
            double aBin = 0.0;

            boolean is01_0 = (model.varType[j0] == MipModel.VAR_BINARY)
                    || (model.varType[j0] == MipModel.VAR_INTEGER && model.lb[j0] >= -1e-9 && model.ub[j0] <= 1.0 + 1e-9);
            boolean is01_1 = (model.varType[j1] == MipModel.VAR_BINARY)
                    || (model.varType[j1] == MipModel.VAR_INTEGER && model.lb[j1] >= -1e-9 && model.ub[j1] <= 1.0 + 1e-9);

            if (!is01_0 && is01_1) {
                contCol = j0;
                binCol = j1;
                aCont = a0;
                aBin = a1;
            } else if (!is01_1 && is01_0) {
                contCol = j1;
                binCol = j0;
                aCont = a1;
                aBin = a0;
            } else {
                continue;
            }

            if (model.lb[contCol] < -1e-9) {
                continue;
            }

            // Check aCont * y + aBin * z <= rhs -> y <= (-aBin/aCont) * z + rhs/aCont
            if (!Double.isInfinite(model.rowRhs[i]) && aCont > 1e-12 && aBin < -1e-12) {
                double coeff = -aBin / aCont;
                double constant = model.rowRhs[i] / aCont;
                if (Math.abs(constant) <= 1e-9 && coeff > 0.0) {
                    VubInfo prev = vubMap.get(contCol);
                    if (prev == null || coeff < prev.coeff) {
                        vubMap.put(contCol, new VubInfo(binCol, coeff, 0.0));
                    }
                }
            }
            // Check aCont * y + aBin * z >= lhs -> (-aCont)*y + (-aBin)*z <= -lhs
            if (!Double.isInfinite(model.rowLhs[i]) && aCont < -1e-12 && aBin > 1e-12) {
                double coeff = aBin / (-aCont);
                double constant = (-model.rowLhs[i]) / (-aCont);
                if (Math.abs(constant) <= 1e-9 && coeff > 0.0) {
                    VubInfo prev = vubMap.get(contCol);
                    if (prev == null || coeff < prev.coeff) {
                        vubMap.put(contCol, new VubInfo(binCol, coeff, 0.0));
                    }
                }
            }
        }
        return vubMap;
    }
}
