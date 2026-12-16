package org.ssclab.pl.milp2;

/**
 * Per-worker, zero-allocation local domain propagator for Branch-and-Cut nodes.
 * Combines:
 * - Incremental sparse 1-pass FBBT / VUB propagation from modified variables
 * - Binary Conflict Graph propagation
 * - Mathematically sound Reduced-Cost Variable Fixing on nonbasic integer/binary vars
 */
public final class NodePropagator {

    private static final int MAX_ROW_POPS = 64;

    private final MipModel model;
    private final int[][] colRows;
    private final Presolver.ConflictGraph conflictGraph;
    private final int[] rowQueue;
    private final int[] rowStamp;
    private final int[] seedBuf;
    private int stamp;

    private SearchNode.BoundDelta resultBounds;

    public NodePropagator(MipModel model, int[][] colRows, Presolver.ConflictGraph conflictGraph) {
        this.model = model;
        this.colRows = colRows;
        this.conflictGraph = conflictGraph;
        this.rowQueue = new int[Math.max(16, model.numRows)];
        this.rowStamp = new int[Math.max(1, model.numRows)];
        this.seedBuf = new int[Math.max(16, model.numVars)];
        this.stamp = 0;
    }

    public SearchNode.BoundDelta getResultBounds() {
        return resultBounds;
    }

    public int[] getSeedBuffer() {
        return seedBuf;
    }

    /**
     * Propagates bound tightenings starting from a single modified variable.
     * Returns false if the node is provably infeasible; updated BoundDelta is in getResultBounds().
     */
    public boolean propagateSingle(int varIdx, double[] lb, double[] ub, SearchNode.BoundDelta baseBounds) {
        if (varIdx < 0 || varIdx >= model.numVars) {
            this.resultBounds = baseBounds;
            return true;
        }
        seedBuf[0] = varIdx;
        return propagate(seedBuf, 1, lb, ub, baseBounds);
    }

    /**
     * Incrementally propagates bound tightenings from seedVars[0..seedCount-1].
     * Updates lb/ub in place and chains tightened bounds onto getResultBounds().
     * Returns false if the node is provably infeasible.
     */
    public boolean propagate(int[] seedVars, int seedCount, double[] lb, double[] ub, SearchNode.BoundDelta baseBounds) {
        this.resultBounds = baseBounds;
        if (seedCount <= 0) {
            return true;
        }

        int curStamp = ++stamp;
        if (curStamp == Integer.MAX_VALUE) {
            java.util.Arrays.fill(rowStamp, 0);
            curStamp = 1;
            stamp = 1;
        }

        int qHead = 0;
        int qTail = 0;
        int qCap = rowQueue.length;

        // Seed rows and conflict-graph implications from initial modified variables
        for (int s = 0; s < seedCount; s++) {
            int j = seedVars[s];
            if (j < 0 || j >= model.numVars) {
                continue;
            }
            if (lb[j] > ub[j] + 1e-5) {
                return false;
            }
            qTail = enqueueIncidentRows(j, curStamp, qTail, qCap);
            qTail = propagateConflicts(j, lb, ub, curStamp, qTail, qCap);
            if (qTail < 0) {
                return false;
            }
        }

        int popped = 0;
        while (qHead < qTail && popped < MAX_ROW_POPS) {
            int r = rowQueue[qHead++];
            popped++;

            int[] cols = model.rowColIdx[r];
            double[] vals = model.rowVal[r];
            int len = cols.length;
            double lhs = model.rowLhs[r];
            double rhs = model.rowRhs[r];

            // Pass A: RHS check & tightening (sum a_k x_k <= rhs)
            if (!Double.isInfinite(rhs)) {
                double minAct = 0.0;
                int minInf = 0;
                int minInfPos = -1;
                for (int k = 0; k < len; k++) {
                    int j = cols[k];
                    double a = vals[k];
                    if (a > 0.0) {
                        double lj = lb[j];
                        if (Double.isInfinite(lj)) {
                            minInf++;
                            minInfPos = k;
                        } else {
                            minAct += a * lj;
                        }
                    } else if (a < 0.0) {
                        double uj = ub[j];
                        if (Double.isInfinite(uj)) {
                            minInf++;
                            minInfPos = k;
                        } else {
                            minAct += a * uj;
                        }
                    }
                }
                if (minInf == 0) {
                    double tol = 1e-5 * (1.0 + Math.abs(rhs) + Math.abs(minAct));
                    if (minAct > rhs + tol) {
                        return false;
                    }
                }
                if (minInf <= 1) {
                    for (int k = 0; k < len; k++) {
                        if (minInf == 1 && k != minInfPos) {
                            continue;
                        }
                        int j = cols[k];
                        if (model.isSemicont[j]) {
                            continue;
                        }
                        double a = vals[k];
                        if (Math.abs(a) < 1e-9) {
                            continue;
                        }
                        double restMin = (minInf == 0)
                                ? (minAct - ((a > 0.0) ? a * lb[j] : a * ub[j]))
                                : minAct;
                        if (a > 0.0) {
                            double eps = 1e-7 * (1.0 + Math.abs(rhs) + Math.abs(restMin));
                            double impUb = (model.varType[j] != MipModel.VAR_CONTINUOUS)
                                    ? Math.floor((rhs - restMin) / a + 1e-6)
                                    : ((rhs - restMin + eps) / a);
                            if (impUb < lb[j] - 1e-5 * (1.0 + Math.abs(lb[j]))) {
                                return false;
                            }
                            if (isSignificantUbTighten(j, impUb, ub[j])) {
                                double newUb = Math.max(lb[j], impUb);
                                ub[j] = newUb;
                                resultBounds = new SearchNode.BoundDelta(resultBounds, j, lb[j], newUb);
                                qTail = enqueueIncidentRows(j, curStamp, qTail, qCap);
                                qTail = propagateConflicts(j, lb, ub, curStamp, qTail, qCap);
                                if (qTail < 0) {
                                    return false;
                                }
                            }
                        } else {
                            double eps = 1e-7 * (1.0 + Math.abs(rhs) + Math.abs(restMin));
                            double impLb = (model.varType[j] != MipModel.VAR_CONTINUOUS)
                                    ? Math.ceil((rhs - restMin) / a - 1e-6)
                                    : ((rhs - restMin + eps) / a);
                            if (impLb > ub[j] + 1e-5 * (1.0 + Math.abs(ub[j]))) {
                                return false;
                            }
                            if (isSignificantLbTighten(j, impLb, lb[j])) {
                                double newLb = Math.min(ub[j], impLb);
                                lb[j] = newLb;
                                resultBounds = new SearchNode.BoundDelta(resultBounds, j, newLb, ub[j]);
                                qTail = enqueueIncidentRows(j, curStamp, qTail, qCap);
                                qTail = propagateConflicts(j, lb, ub, curStamp, qTail, qCap);
                                if (qTail < 0) {
                                    return false;
                                }
                            }
                        }
                    }
                }
            }

            // Pass B: LHS check & tightening (sum a_k x_k >= lhs), computed on fresh bounds
            if (!Double.isInfinite(lhs)) {
                double maxAct = 0.0;
                int maxInf = 0;
                int maxInfPos = -1;
                for (int k = 0; k < len; k++) {
                    int j = cols[k];
                    double a = vals[k];
                    if (a > 0.0) {
                        double uj = ub[j];
                        if (Double.isInfinite(uj)) {
                            maxInf++;
                            maxInfPos = k;
                        } else {
                            maxAct += a * uj;
                        }
                    } else if (a < 0.0) {
                        double lj = lb[j];
                        if (Double.isInfinite(lj)) {
                            maxInf++;
                            maxInfPos = k;
                        } else {
                            maxAct += a * lj;
                        }
                    }
                }
                if (maxInf == 0) {
                    double tol = 1e-5 * (1.0 + Math.abs(lhs) + Math.abs(maxAct));
                    if (maxAct < lhs - tol) {
                        return false;
                    }
                }
                if (maxInf <= 1) {
                    for (int k = 0; k < len; k++) {
                        if (maxInf == 1 && k != maxInfPos) {
                            continue;
                        }
                        int j = cols[k];
                        if (model.isSemicont[j]) {
                            continue;
                        }
                        double a = vals[k];
                        if (Math.abs(a) < 1e-9) {
                            continue;
                        }
                        double restMax = (maxInf == 0)
                                ? (maxAct - ((a > 0.0) ? a * ub[j] : a * lb[j]))
                                : maxAct;
                        if (a > 0.0) {
                            double eps = 1e-7 * (1.0 + Math.abs(lhs) + Math.abs(restMax));
                            double impLb = (model.varType[j] != MipModel.VAR_CONTINUOUS)
                                    ? Math.ceil((lhs - restMax) / a - 1e-6)
                                    : ((lhs - restMax - eps) / a);
                            if (impLb > ub[j] + 1e-5 * (1.0 + Math.abs(ub[j]))) {
                                return false;
                            }
                            if (isSignificantLbTighten(j, impLb, lb[j])) {
                                double newLb = Math.min(ub[j], impLb);
                                lb[j] = newLb;
                                resultBounds = new SearchNode.BoundDelta(resultBounds, j, newLb, ub[j]);
                                qTail = enqueueIncidentRows(j, curStamp, qTail, qCap);
                                qTail = propagateConflicts(j, lb, ub, curStamp, qTail, qCap);
                                if (qTail < 0) {
                                    return false;
                                }
                            }
                        } else {
                            double eps = 1e-7 * (1.0 + Math.abs(lhs) + Math.abs(restMax));
                            double impUb = (model.varType[j] != MipModel.VAR_CONTINUOUS)
                                    ? Math.floor((lhs - restMax) / a + 1e-6)
                                    : ((lhs - restMax - eps) / a);
                            if (impUb < lb[j] - 1e-5 * (1.0 + Math.abs(lb[j]))) {
                                return false;
                            }
                            if (isSignificantUbTighten(j, impUb, ub[j])) {
                                double newUb = Math.max(lb[j], impUb);
                                ub[j] = newUb;
                                resultBounds = new SearchNode.BoundDelta(resultBounds, j, lb[j], newUb);
                                qTail = enqueueIncidentRows(j, curStamp, qTail, qCap);
                                qTail = propagateConflicts(j, lb, ub, curStamp, qTail, qCap);
                                if (qTail < 0) {
                                    return false;
                                }
                            }
                        }
                    }
                }
            }
        }

        return true;
    }

    /**
     * Applies mathematically sound reduced-cost variable fixing on nonbasic integer/binary
     * variables using the current optimal LP duals and global cutoff.
     * Tightened variable indices are written into seedBuf[0..count-1] and chained onto getResultBounds().
     * Returns the number of variables tightened.
     */
    public int applyReducedCostFixing(
            double objVal,
            double globalCutoff,
            double[] reducedCosts,
            byte[] varStatus,
            double[] lb,
            double[] ub,
            SearchNode.BoundDelta baseBounds) {

        this.resultBounds = baseBounds;
        if (reducedCosts == null || varStatus == null || !Double.isFinite(globalCutoff) || !Double.isFinite(objVal)) {
            return 0;
        }
        double gap = globalCutoff - objVal;
        if (gap <= 0.0 || gap > 1e12) {
            return 0;
        }
        int n = model.numVars;
        if (reducedCosts.length < n || varStatus.length < n) {
            return 0;
        }

        // Verify structural dual feasibility before trusting reduced costs for fixing
        for (int j = 0; j < n; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.AT_LOWER && reducedCosts[j] < -1e-5) {
                return 0;
            }
            if (st == BasisSnapshot.AT_UPPER && reducedCosts[j] > 1e-5) {
                return 0;
            }
        }

        double safeGap = gap + 1e-6 * (1.0 + Math.abs(globalCutoff));
        int fixedCnt = 0;

        for (int j = 0; j < n; j++) {
            if (model.varType[j] == MipModel.VAR_CONTINUOUS || model.isSemicont[j]) {
                continue;
            }
            double lj = lb[j];
            double uj = ub[j];
            if (uj - lj <= 1e-6) {
                continue;
            }
            byte st = varStatus[j];
            double dj = reducedCosts[j];
            if (st == BasisSnapshot.AT_LOWER && dj > 1e-6 && !Double.isInfinite(lj)) {
                double maxDelta = safeGap / dj;
                if (Double.isInfinite(uj) || lj + maxDelta < uj - 0.5) {
                    double newUb = Math.floor(lj + maxDelta);
                    if (newUb < uj - 1e-9 && newUb >= lj - 1e-9) {
                        double clampedUb = Math.max(lj, newUb);
                        ub[j] = clampedUb;
                        resultBounds = new SearchNode.BoundDelta(resultBounds, j, lj, clampedUb);
                        seedBuf[fixedCnt++] = j;
                    }
                }
            } else if (st == BasisSnapshot.AT_UPPER && dj < -1e-6 && !Double.isInfinite(uj)) {
                double maxDelta = safeGap / (-dj);
                if (Double.isInfinite(lj) || uj - maxDelta > lj + 0.5) {
                    double newLb = Math.ceil(uj - maxDelta);
                    if (newLb > lj + 1e-9 && newLb <= uj + 1e-9) {
                        double clampedLb = Math.min(uj, newLb);
                        lb[j] = clampedLb;
                        resultBounds = new SearchNode.BoundDelta(resultBounds, j, clampedLb, uj);
                        seedBuf[fixedCnt++] = j;
                    }
                }
            }
        }

        return fixedCnt;
    }

    private boolean isSignificantUbTighten(int j, double impUb, double curUb) {
        if (Double.isInfinite(curUb)) {
            return true;
        }
        if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
            return impUb <= curUb - 1.0 + 1e-9;
        }
        return impUb < curUb - Math.max(1e-5, 1e-4 * Math.abs(curUb));
    }

    private boolean isSignificantLbTighten(int j, double impLb, double curLb) {
        if (Double.isInfinite(curLb)) {
            return true;
        }
        if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
            return impLb >= curLb + 1.0 - 1e-9;
        }
        return impLb > curLb + Math.max(1e-5, 1e-4 * Math.abs(curLb));
    }

    private int enqueueIncidentRows(int j, int curStamp, int qTail, int qCap) {
        int[] rows = colRows[j];
        for (int k = 0; k < rows.length; k++) {
            int r = rows[k];
            if (rowStamp[r] != curStamp && qTail < qCap) {
                rowStamp[r] = curStamp;
                rowQueue[qTail++] = r;
            }
        }
        return qTail;
    }

    private int propagateConflicts(int j, double[] lb, double[] ub, int curStamp, int qTail, int qCap) {
        if (conflictGraph == null || conflictGraph.isEmpty() || model.varType[j] != MipModel.VAR_BINARY) {
            return qTail;
        }
        int fixedLit = -1;
        if (lb[j] >= 1.0 - 1e-6 && ub[j] >= 1.0 - 1e-6) {
            fixedLit = 2 * j; // x_j = 1
        } else if (ub[j] <= 1e-6 && lb[j] <= 1e-6) {
            fixedLit = 2 * j + 1; // x_j = 0
        }
        if (fixedLit < 0) {
            return qTail;
        }
        int[] neighbors = conflictGraph.getNeighbors(fixedLit);
        for (int k = 0; k < neighbors.length; k++) {
            int nbLit = neighbors[k];
            int nbVar = nbLit >>> 1;
            if (nbVar < 0 || nbVar >= model.numVars || model.isSemicont[nbVar]) {
                continue;
            }
            if ((nbLit & 1) == 0) {
                // Conflict with (x_nbVar = 1) => must fix x_nbVar = 0
                if (lb[nbVar] > 1e-5) {
                    return -1; // infeasible
                }
                if (ub[nbVar] > 1e-6) {
                    ub[nbVar] = 0.0;
                    resultBounds = new SearchNode.BoundDelta(resultBounds, nbVar, lb[nbVar], 0.0);
                    qTail = enqueueIncidentRows(nbVar, curStamp, qTail, qCap);
                }
            } else {
                // Conflict with (x_nbVar = 0) => must fix x_nbVar = 1
                if (ub[nbVar] < 1.0 - 1e-5) {
                    return -1; // infeasible
                }
                if (lb[nbVar] < 1.0 - 1e-6) {
                    lb[nbVar] = 1.0;
                    resultBounds = new SearchNode.BoundDelta(resultBounds, nbVar, 1.0, ub[nbVar]);
                    qTail = enqueueIncidentRows(nbVar, curStamp, qTail, qCap);
                }
            }
        }
        return qTail;
    }
}
