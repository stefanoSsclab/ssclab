package org.ssclab.pl.milp2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Generates, validates, scores, and filters cutting planes:
 * GMI, MIR, Lifted Knapsack Cover, Clique, and Flow Cover cuts.
 */
public final class CutManager {

    private final MipModel model;
    private final SolverConfig config;
    private final Presolver.ConflictGraph conflictGraph;
    private final Presolver.VubInfo[] vubByCol;
    private final boolean hasVubs;
    private final double objNorm;
    private final SolverStats stats;

    private double[] alphaBuf;
    private final double[] denseCut;
    private final int[] nzIdx;
    private final boolean[] inNz;
    private final boolean[] isIntRow;
    private final List<LotSizingChain> lotSizingChains;
    private final List<int[][]> packingOrbitopes;

    private static final class LotSizingRow {
        final int rowIdx;
        final int[] negCols; // up to 2 non-VUB continuous vars with coeff == -1.0 (e.g. -S_t and -B_{t-1})
        final int[] vubCols;
        final double[] vubCoeffs;
        final int[] posCols; // non-VUB positive continuous vars (includes potential S_{t-1} and B_t)
        final double[] posCoeffs;
        final double demand;

        LotSizingRow(int rowIdx, int[] negCols, int[] vubCols, double[] vubCoeffs,
                int[] posCols, double[] posCoeffs, double demand) {
            this.rowIdx = rowIdx;
            this.negCols = negCols;
            this.vubCols = vubCols;
            this.vubCoeffs = vubCoeffs;
            this.posCols = posCols;
            this.posCoeffs = posCoeffs;
            this.demand = demand;
        }
    }

    private static final class LotSizingChain {
        final LotSizingRow[] rows;
        final int[] linkStock;   // linkStock[k]: var with -1 in rows[k-1] and +1 in rows[k] (-1 for k=0 or none)
        final int[] linkBacklog; // linkBacklog[k]: var with +1 in rows[k] and -1 in rows[k+1] (-1 for k=L-1 or none)
        final boolean hasBacklogging;

        LotSizingChain(LotSizingRow[] rows, int[] linkStock, int[] linkBacklog, boolean hasBacklogging) {
            this.rows = rows;
            this.linkStock = linkStock;
            this.linkBacklog = linkBacklog;
            this.hasBacklogging = hasBacklogging;
        }
    }

    public CutManager(MipModel model, SolverConfig config,
            Presolver.ConflictGraph conflictGraph,
            Map<Integer, Presolver.VubInfo> vubMap,
            SolverStats stats) {
        this(model, config, conflictGraph, vubMap, stats, Collections.<int[][]>emptyList());
    }

    public CutManager(MipModel model, SolverConfig config,
            Presolver.ConflictGraph conflictGraph,
            Map<Integer, Presolver.VubInfo> vubMap,
            SolverStats stats,
            List<int[][]> packingOrbitopes) {
        this.model = model;
        this.config = config;
        this.conflictGraph = conflictGraph;
        this.vubByCol = new Presolver.VubInfo[model.numVars];
        boolean anyVub = false;
        if (vubMap != null && !vubMap.isEmpty()) {
            for (Map.Entry<Integer, Presolver.VubInfo> e : vubMap.entrySet()) {
                int col = e.getKey();
                if (col >= 0 && col < model.numVars && e.getValue() != null) {
                    this.vubByCol[col] = e.getValue();
                    anyVub = true;
                }
            }
        }
        this.hasVubs = anyVub;
        double oNormSq = 0.0;
        for (int j = 0; j < model.numVars; j++) {
            oNormSq += model.obj[j] * model.obj[j];
        }
        this.objNorm = Math.sqrt(oNormSq);
        this.stats = stats;
        this.packingOrbitopes = (packingOrbitopes != null)
                ? packingOrbitopes
                : Collections.<int[][]>emptyList();

        int maxCols = model.numVars + model.numRows + 2048;
        this.alphaBuf = new double[maxCols];
        this.denseCut = new double[model.numVars];
        this.nzIdx = new int[model.numVars];
        this.inNz = new boolean[model.numVars];
        this.isIntRow = new boolean[model.numRows];

        for (int i = 0; i < model.numRows; i++) {
            isIntRow[i] = checkRowAllInteger(i);
        }
        this.lotSizingChains = this.hasVubs
                ? detectLotSizingChains()
                : Collections.<LotSizingChain>emptyList();
    }

    private boolean checkRowAllInteger(int row) {
        if (!Double.isInfinite(model.rowLhs[row]) && Math.abs(model.rowLhs[row] - Math.rint(model.rowLhs[row])) > 1e-11) {
            return false;
        }
        if (!Double.isInfinite(model.rowRhs[row]) && Math.abs(model.rowRhs[row] - Math.rint(model.rowRhs[row])) > 1e-11) {
            return false;
        }
        int[] cols = model.rowColIdx[row];
        double[] vals = model.rowVal[row];
        for (int k = 0; k < cols.length; k++) {
            if (model.varType[cols[k]] == MipModel.VAR_CONTINUOUS) {
                return false;
            }
            if (Math.abs(vals[k] - Math.rint(vals[k])) > 1e-11) {
                return false;
            }
        }
        return true;
    }

    /**
     * Generates and filters a round of cuts at the current LP optimum.
     */
    public List<Cut> separate(DualSimplexSolver solver, double[] xLp, double[] nodeLb, double[] nodeUb, boolean isRoot) {
        long t0 = System.nanoTime();
        List<Cut> candidates = new ArrayList<>();

        double minEfficacy = isRoot ? config.minCutEfficacyRoot : config.minCutEfficacyTree;
        int maxCuts = isRoot ? config.maxCutsPerRoundRoot : config.maxCutsPerRoundTree;

        generateGmiCuts(solver, xLp, nodeLb, nodeUb, minEfficacy, candidates);
        generateMirCuts(xLp, nodeLb, nodeUb, minEfficacy, isRoot, candidates);
        if (isRoot || model.numRows <= 1000) {
            generateZeroHalfCuts(xLp, nodeLb, nodeUb, minEfficacy, isRoot, candidates);
        }
        generateCoverCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
        if (conflictGraph != null && !conflictGraph.isEmpty()) {
            generateCliqueCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
            generateOddCycleCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
        }
        if (!packingOrbitopes.isEmpty()) {
            generateOrbitopeCuts(xLp, minEfficacy, candidates);
        }
        if (hasVubs) {
            generateFlowCoverCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
            if (!lotSizingChains.isEmpty()) {
                generateLotSizingCuts(xLp, nodeLb, nodeUb, minEfficacy, isRoot, candidates);
            }
        }

        stats.cutsGenerated.addAndGet(candidates.size());

        List<Cut> selected = selectAndFilter(candidates, maxCuts, minEfficacy);
        stats.cutsAdded.addAndGet(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            switch (selected.get(i).type) {
                case GMI: stats.gmiCuts.incrementAndGet(); break;
                case MIR: stats.mirCuts.incrementAndGet(); break;
                case COVER: stats.coverCuts.incrementAndGet(); break;
                case CLIQUE: stats.cliqueCuts.incrementAndGet(); break;
                case FLOW_COVER: stats.flowCoverCuts.incrementAndGet(); break;
            }
        }

        stats.cutTimeNanos.addAndGet(System.nanoTime() - t0);
        return selected;
    }

    private void generateGmiCuts(DualSimplexSolver solver, double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, List<Cut> out) {
        int m = solver.getNumRows();
        int n = model.numVars;
        int totalCols = n + m;
        int gmiLimit = 30;
        int generated = 0;

        // Pass 0: standard fractionality [0.02, 0.98]; Pass 1 (if budget left): small-frac [5e-4, 0.02) U (0.98, 1-5e-4]
        for (int gPass = 0; gPass < 2 && generated < gmiLimit; gPass++) {
            for (int r = 0; r < m && generated < gmiLimit; r++) {
                int basicCol = solver.getBasicVar(r);
                if (basicCol >= n || model.varType[basicCol] == MipModel.VAR_CONTINUOUS) {
                    continue;
                }
                double xb = solver.getBasicValue(r);
                double f0 = xb - Math.floor(xb);
                if (gPass == 0) {
                    if (f0 < 0.02 || f0 > 0.98) {
                        continue;
                    }
                } else {
                    boolean inSmallBand = (f0 >= 5e-4 && f0 < 0.02) || (f0 > 0.98 && f0 <= 1.0 - 5e-4);
                    if (!inSmallBand) {
                        continue;
                    }
                }

                if (alphaBuf.length < totalCols) {
                    alphaBuf = new double[totalCols + 512];
                }
                solver.extractTableauRow(r, alphaBuf);

                // Check no nonzero free nonbasic variables
                boolean hasFree = false;
                for (int j = 0; j < totalCols; j++) {
                    if (solver.getVarStatus(j) == BasisSnapshot.FREE && Math.abs(alphaBuf[j]) > 1e-11) {
                        hasFree = true;
                        break;
                    }
                }
                if (hasFree) {
                    continue;
                }

                // Build cut in structural x-space: sum denseCut[k]*x_k <= cutRhs
                int nzCount = 0;
                double cutRhs = -1.0; // starts from sum g_j u_j >= 1 -> -sum g_j u_j <= -1

                boolean aborted = false;
                for (int j = 0; j < totalCols; j++) {
                    byte st = solver.getVarStatus(j);
                    if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED || st == BasisSnapshot.FREE) {
                        continue;
                    }
                    double alpha = alphaBuf[j];
                    if (Math.abs(alpha) <= 1e-12) {
                        continue;
                    }

                    // Shift to non-negative u_j >= 0
                    double aPrime = (st == BasisSnapshot.AT_LOWER) ? alpha : -alpha;
                    boolean uInt = false;
                    if (j < n) {
                        uInt = (model.varType[j] != MipModel.VAR_CONTINUOUS);
                    } else {
                        int rowIdx = j - n;
                        if (rowIdx < model.numRows) {
                            uInt = isIntRow[rowIdx];
                        }
                    }

                    double g;
                    if (uInt) {
                        double fj = aPrime - Math.floor(aPrime);
                        if (fj <= 1e-12 || fj >= 1.0 - 1e-12) {
                            continue;
                        }
                        g = (fj <= f0) ? (fj / f0) : ((1.0 - fj) / (1.0 - f0));
                    } else {
                        g = (aPrime >= 0.0) ? (aPrime / f0) : (-aPrime / (1.0 - f0));
                    }
                    if (g <= 1e-13) {
                        continue;
                    }

                    // -g * u_j <= ...
                    if (j < n) {
                        double bnd = (st == BasisSnapshot.AT_LOWER) ? nodeLb[j] : nodeUb[j];
                        if (Double.isInfinite(bnd)) {
                            aborted = true;
                            break;
                        }
                        double coeff = (st == BasisSnapshot.AT_LOWER) ? -g : g;
                        if (!inNz[j]) {
                            inNz[j] = true;
                            nzIdx[nzCount++] = j;
                            denseCut[j] = coeff;
                        } else {
                            denseCut[j] += coeff;
                        }
                        cutRhs += (st == BasisSnapshot.AT_LOWER) ? (-g * bnd) : (g * bnd);
                    } else {
                        int rowIdx = j - n;
                        double bnd = (st == BasisSnapshot.AT_LOWER) ? solver.getColLb(j) : solver.getColUb(j);
                        if (Double.isInfinite(bnd)) {
                            aborted = true;
                            break;
                        }
                        double sign = (st == BasisSnapshot.AT_LOWER) ? -g : g;
                        int[] rCols;
                        double[] rVals;
                        if (rowIdx < model.numRows) {
                            rCols = model.rowColIdx[rowIdx];
                            rVals = model.rowVal[rowIdx];
                        } else {
                            rCols = solver.getMatrix().getRowCols(rowIdx);
                            rVals = solver.getMatrix().getRowVals(rowIdx);
                        }
                        for (int t = 0; t < rCols.length; t++) {
                            int col = rCols[t];
                            double c = sign * rVals[t];
                            if (!inNz[col]) {
                                inNz[col] = true;
                                nzIdx[nzCount++] = col;
                                denseCut[col] = c;
                            } else {
                                denseCut[col] += c;
                            }
                        }
                        cutRhs += sign * bnd;
                    }
                }

                if (aborted) {
                    clearDense(nzCount);
                    continue;
                }

                Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.GMI, xLp, minEfficacy);
                clearDense(nzCount);
                if (cut != null) {
                    out.add(cut);
                    generated++;
                }
            }
        }
    }

    private void generateMirCuts(double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy,
            boolean isRoot, List<Cut> out) {
        for (int i = 0; i < model.numRows; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 2 || cols.length > 200) {
                continue;
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                tryMirOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                if (hasVubs) {
                    tryVubMirOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                }
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                tryMirOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                if (hasVubs) {
                    tryVubMirOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                }
            }
        }
        if (isRoot) {
            generateAggregatedMirCuts(xLp, nodeLb, nodeUb, minEfficacy, out);
            if (hasVubs) {
                generatePathFlowMirCuts(xLp, nodeLb, nodeUb, minEfficacy, out);
            }
        }
    }

    /**
     * Marchand-Wolsey 2-row aggregation + c-MIR at the root node.
     * Combines two tight/nearly-tight sparse rows to cancel an active continuous linking variable
     * (essential for fixed-charge network problems like bell3a/bell5 where demands live in
     * pure-continuous rows and capacities live in zero-RHS rows).
     */
    private void generateAggregatedMirCuts(double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, List<Cut> out) {
        int m = model.numRows;
        int n = model.numVars;
        if (m < 2 || m > 2000) {
            return;
        }
        int[][] colRows = model.getColRowsForPropagation(m, 48);

        // Identify tight/nearly-tight directional base rows (rowIdx, sign: +1 for <= rhs, -1 for >= lhs)
        boolean[] tightRhs = new boolean[m];
        boolean[] tightLhs = new boolean[m];
        for (int i = 0; i < m; i++) {
            int[] cols = model.rowColIdx[i];
            if (cols.length < 2 || cols.length > 48) {
                continue;
            }
            double[] vals = model.rowVal[i];
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                act += vals[k] * xLp[cols[k]];
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                double slack = model.rowRhs[i] - act;
                tightRhs[i] = slack >= -1e-4 * (1.0 + Math.abs(model.rowRhs[i]))
                        && slack <= 1e-2 * (1.0 + Math.abs(model.rowRhs[i]));
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                double slack = act - model.rowLhs[i];
                tightLhs[i] = slack >= -1e-4 * (1.0 + Math.abs(model.rowLhs[i]))
                        && slack <= 1e-2 * (1.0 + Math.abs(model.rowLhs[i]));
            }
        }

        double[] aggDense = new double[n];
        int[] aggIdx = new int[n];
        boolean[] aggIn = new boolean[n];
        int pairsTried = 0;
        final int MAX_PAIRS = 400;

        for (int r1 = 0; r1 < m && pairsTried < MAX_PAIRS; r1++) {
            if (!tightRhs[r1] && !tightLhs[r1]) {
                continue;
            }
            int[] c1 = model.rowColIdx[r1];
            double[] v1 = model.rowVal[r1];

            for (int passSign = 0; passSign < 2 && pairsTried < MAX_PAIRS; passSign++) {
                double s1;
                double b1;
                if (passSign == 0) {
                    if (!tightRhs[r1]) continue;
                    s1 = 1.0;
                    b1 = model.rowRhs[r1];
                } else {
                    if (!tightLhs[r1]) continue;
                    s1 = -1.0;
                    b1 = -model.rowLhs[r1];
                }
                if (Math.abs(b1) <= 1e-9) {
                    continue; // prioritize rows with nonzero RHS as base row r1
                }

                // Try cancelling an active continuous variable in r1 using a tight row r2
                for (int k1 = 0; k1 < c1.length && pairsTried < MAX_PAIRS; k1++) {
                    int linkVar = c1[k1];
                    if (model.varType[linkVar] != MipModel.VAR_CONTINUOUS) {
                        continue;
                    }
                    // Prefer continuous variable strictly away from its finite bounds
                    boolean awayLb = Double.isInfinite(nodeLb[linkVar]) || xLp[linkVar] > nodeLb[linkVar] + 1e-6;
                    boolean awayUb = Double.isInfinite(nodeUb[linkVar]) || xLp[linkVar] < nodeUb[linkVar] - 1e-6;
                    if (!awayLb || !awayUb) {
                        continue;
                    }
                    double a1 = s1 * v1[k1];
                    if (Math.abs(a1) < 1e-9) {
                        continue;
                    }

                    int[] inc = colRows[linkVar];
                    for (int t = 0; t < inc.length && pairsTried < MAX_PAIRS; t++) {
                        int r2 = inc[t];
                        if (r2 == r1 || (!tightRhs[r2] && !tightLhs[r2])) {
                            continue;
                        }
                        int[] c2 = model.rowColIdx[r2];
                        double[] v2 = model.rowVal[r2];
                        double rawA2 = 0.0;
                        boolean hasIntInR2 = false;
                        for (int k2 = 0; k2 < c2.length; k2++) {
                            if (c2[k2] == linkVar) {
                                rawA2 = v2[k2];
                            }
                            if (model.varType[c2[k2]] != MipModel.VAR_CONTINUOUS) {
                                hasIntInR2 = true;
                            }
                        }
                        if (!hasIntInR2 || Math.abs(rawA2) < 1e-9) {
                            continue;
                        }

                        // Choose s2 so that s2 * rawA2 has opposite sign to a1 (multiplier mu2 > 0)
                        double s2;
                        double b2;
                        if (a1 * rawA2 < 0.0) {
                            if (!tightRhs[r2]) continue;
                            s2 = 1.0;
                            b2 = model.rowRhs[r2];
                        } else {
                            if (!tightLhs[r2]) continue;
                            s2 = -1.0;
                            b2 = -model.rowLhs[r2];
                        }
                        double a2 = s2 * rawA2;
                        double mu2 = -a1 / a2; // strictly > 0
                        if (mu2 < 1e-5 || mu2 > 1e5) {
                            continue;
                        }

                        // Build aggregated row: (s1 * r1) + mu2 * (s2 * r2) <= b1 + mu2 * b2
                        int cnt = 0;
                        for (int p = 0; p < c1.length; p++) {
                            int col = c1[p];
                            double coeff = s1 * v1[p];
                            aggIn[col] = true;
                            aggIdx[cnt++] = col;
                            aggDense[col] = coeff;
                        }
                        for (int p = 0; p < c2.length; p++) {
                            int col = c2[p];
                            double coeff = mu2 * s2 * v2[p];
                            if (!aggIn[col]) {
                                aggIn[col] = true;
                                aggIdx[cnt++] = col;
                                aggDense[col] = coeff;
                            } else {
                                aggDense[col] += coeff;
                            }
                        }

                        int clean = 0;
                        for (int p = 0; p < cnt; p++) {
                            if (Math.abs(aggDense[aggIdx[p]]) > 1e-11) {
                                clean++;
                            }
                        }
                        if (clean >= 2 && clean <= 80) {
                            int[] aCols = new int[clean];
                            double[] aVals = new double[clean];
                            int q = 0;
                            for (int p = 0; p < cnt; p++) {
                                int col = aggIdx[p];
                                double val = aggDense[col];
                                if (Math.abs(val) > 1e-11) {
                                    aCols[q] = col;
                                    aVals[q] = val;
                                    q++;
                                }
                            }
                            pairsTried++;
                            double aggRhs = b1 + mu2 * b2;
                            tryMirOnRow(aCols, aVals, 1.0, aggRhs, xLp, nodeLb, nodeUb, minEfficacy, out);
                            if (hasVubs) {
                                tryVubMirOnRow(aCols, aVals, 1.0, aggRhs, xLp, nodeLb, nodeUb, minEfficacy, out);
                            }
                        }
                        for (int p = 0; p < cnt; p++) {
                            int col = aggIdx[p];
                            aggDense[col] = 0.0;
                            aggIn[col] = false;
                        }
                    }
                }
            }
        }
    }

    /**
     * Multi-row flow/inventory path aggregation + VUB-MIR / Flow Cover at the root node.
     * Telescopes non-VUB continuous linking variables (e.g. lot-sizing inventory S_{i,t})
     * and active flow arcs across up to 10 tight rows to expose multi-period (l, S) and
     * multi-node cut-set inequalities.
     */
    private void generatePathFlowMirCuts(double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, List<Cut> out) {
        int m = model.numRows;
        int n = model.numVars;
        if (m < 2 || m > 3000 || !hasVubs) {
            return;
        }

        // Identify pure 2-var VUB rows (skip them as path steps; VUBs are handled directly by tryVubMirOnRow)
        boolean[] isVubRow = new boolean[m];
        boolean[] tightRhs = new boolean[m];
        boolean[] tightLhs = new boolean[m];
        for (int i = 0; i < m; i++) {
            int[] cols = model.rowColIdx[i];
            if (cols.length < 2 || cols.length > 48) {
                continue;
            }
            if (cols.length == 2) {
                boolean b0 = (model.varType[cols[0]] == MipModel.VAR_BINARY);
                boolean b1 = (model.varType[cols[1]] == MipModel.VAR_BINARY);
                if (b0 != b1) {
                    isVubRow[i] = true;
                    continue;
                }
            }
            double[] vals = model.rowVal[i];
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                act += vals[k] * xLp[cols[k]];
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                double slack = model.rowRhs[i] - act;
                tightRhs[i] = slack >= -1e-4 * (1.0 + Math.abs(model.rowRhs[i]))
                        && slack <= 1e-3 * (1.0 + Math.abs(model.rowRhs[i]));
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                double slack = act - model.rowLhs[i];
                tightLhs[i] = slack >= -1e-4 * (1.0 + Math.abs(model.rowLhs[i]))
                        && slack <= 1e-3 * (1.0 + Math.abs(model.rowLhs[i]));
            }
        }

        int[][] colRows = model.getColRowsForPropagation(m, 48);
        double[] aggDense = new double[n];
        int[] aggIdx = new int[n];
        boolean[] aggIn = new boolean[n];
        int[] rowStamp = new int[m];
        int curStamp = 0;

        int totalStepsTried = 0;
        final int MAX_TOTAL_STEPS = 5000;
        final int MAX_PATH_LEN = 12;
        final int outStart = out.size();
        final int MAX_PATH_CUTS = 400;

        for (int r1 = 0; r1 < m && totalStepsTried < MAX_TOTAL_STEPS && (out.size() - outStart) < MAX_PATH_CUTS; r1++) {
            if (isVubRow[r1] || (!tightRhs[r1] && !tightLhs[r1])) {
                continue;
            }
            int[] c1 = model.rowColIdx[r1];
            double[] v1 = model.rowVal[r1];

            for (int passSign = 0; passSign < 2 && totalStepsTried < MAX_TOTAL_STEPS && (out.size() - outStart) < MAX_PATH_CUTS; passSign++) {
                double s1;
                double aggRhs;
                if (passSign == 0) {
                    if (!tightRhs[r1]) continue;
                    s1 = 1.0;
                    aggRhs = model.rowRhs[r1];
                } else {
                    if (!tightLhs[r1]) continue;
                    s1 = -1.0;
                    aggRhs = -model.rowLhs[r1];
                }

                // Initialize aggregated row with s1 * r1
                curStamp++;
                rowStamp[r1] = curStamp;
                int cnt = 0;
                for (int k = 0; k < c1.length; k++) {
                    int col = c1[k];
                    aggIn[col] = true;
                    aggIdx[cnt++] = col;
                    aggDense[col] = s1 * v1[k];
                }

                for (int step = 0; step < MAX_PATH_LEN && totalStepsTried < MAX_TOTAL_STEPS && (out.size() - outStart) < MAX_PATH_CUTS; step++) {
                    // Pick best continuous linking variable with negative coeff to cancel:
                    // Priority 1: non-VUB continuous var (e.g. lot-sizing stock S_t)
                    // Priority 2: active VUB continuous var (multi-node flow cut-sets)
                    int linkVar = -1;
                    double bestPrio = -1.0;
                    for (int p = 0; p < cnt; p++) {
                        int j = aggIdx[p];
                        if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                            continue;
                        }
                        double a = aggDense[j];
                        if (a >= -1e-9) {
                            continue;
                        }
                        double prio;
                        if (vubByCol[j] == null) {
                            prio = 100.0 + Math.abs(xLp[j]);
                        } else if (Double.isInfinite(nodeLb[j]) || xLp[j] > nodeLb[j] + 1e-5) {
                            prio = 1.0 + xLp[j];
                        } else {
                            continue;
                        }
                        if (prio > bestPrio) {
                            bestPrio = prio;
                            linkVar = j;
                        }
                    }
                    if (linkVar < 0) {
                        break;
                    }

                    double a1 = aggDense[linkVar];
                    int[] inc = colRows[linkVar];
                    int chosenR2 = -1;
                    double chosenS2 = 0.0;
                    double chosenB2 = 0.0;
                    double chosenMult = 0.0;

                    for (int t = 0; t < inc.length; t++) {
                        int r2 = inc[t];
                        if (r2 >= m || isVubRow[r2] || rowStamp[r2] == curStamp
                                || (!tightRhs[r2] && !tightLhs[r2])) {
                            continue;
                        }
                        int[] c2 = model.rowColIdx[r2];
                        double[] v2 = model.rowVal[r2];
                        double rawA2 = 0.0;
                        for (int k2 = 0; k2 < c2.length; k2++) {
                            if (c2[k2] == linkVar) {
                                rawA2 = v2[k2];
                                break;
                            }
                        }
                        if (Math.abs(rawA2) <= 1e-9) {
                            continue;
                        }
                        double s2, b2;
                        if (a1 * rawA2 < 0.0) {
                            if (!tightRhs[r2]) continue;
                            s2 = 1.0;
                            b2 = model.rowRhs[r2];
                        } else {
                            if (!tightLhs[r2]) continue;
                            s2 = -1.0;
                            b2 = -model.rowLhs[r2];
                        }
                        double mult = -a1 / (s2 * rawA2);
                        if (mult >= 1e-3 && mult <= 1e3) {
                            chosenR2 = r2;
                            chosenS2 = s2;
                            chosenB2 = b2;
                            chosenMult = mult;
                            break;
                        }
                    }
                    if (chosenR2 < 0) {
                        break;
                    }

                    rowStamp[chosenR2] = curStamp;
                    int[] c2 = model.rowColIdx[chosenR2];
                    double[] v2 = model.rowVal[chosenR2];
                    for (int k2 = 0; k2 < c2.length; k2++) {
                        int col = c2[k2];
                        double add = chosenMult * chosenS2 * v2[k2];
                        if (!aggIn[col]) {
                            aggIn[col] = true;
                            aggIdx[cnt++] = col;
                            aggDense[col] = add;
                        } else {
                            aggDense[col] += add;
                        }
                    }
                    aggRhs += chosenMult * chosenB2;

                    int clean = 0;
                    for (int p = 0; p < cnt; p++) {
                        if (Math.abs(aggDense[aggIdx[p]]) > 1e-11) {
                            clean++;
                        }
                    }
                    if (clean < 2 || clean > 64) {
                        break;
                    }

                    int[] aCols = new int[clean];
                    double[] aVals = new double[clean];
                    int q = 0;
                    for (int p = 0; p < cnt; p++) {
                        int col = aggIdx[p];
                        double val = aggDense[col];
                        if (Math.abs(val) > 1e-11) {
                            aCols[q] = col;
                            aVals[q] = val;
                            q++;
                        }
                    }
                    totalStepsTried++;
                    tryVubMirOnRow(aCols, aVals, 1.0, aggRhs, xLp, nodeLb, nodeUb, minEfficacy, out);
                    tryReverseFlowCoverOnRow(aCols, aVals, 1.0, aggRhs, xLp, nodeLb, nodeUb, minEfficacy, out);
                    tryFlowCoverOnRow(aCols, aVals, 1.0, aggRhs, xLp, nodeLb, nodeUb, minEfficacy, out);
                }

                for (int p = 0; p < cnt; p++) {
                    int col = aggIdx[p];
                    aggDense[col] = 0.0;
                    aggIn[col] = false;
                }
            }
        }
    }

    private void tryMirOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        int len = cols.length;
        boolean[] complemented = new boolean[len];
        double bPrime = rhs;
        boolean hasFracInt = false;

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            boolean finLb = !Double.isInfinite(nodeLb[j]);
            boolean finUb = !Double.isInfinite(nodeUb[j]);
            if (!finLb && !finUb) {
                return;
            }
            if (finLb && finUb) {
                complemented[k] = (nodeUb[j] - xLp[j]) < (xLp[j] - nodeLb[j]);
            } else {
                complemented[k] = !finLb;
            }
            double a = rowSign * vals[k];
            if (complemented[k]) {
                bPrime -= a * nodeUb[j];
            } else {
                bPrime -= a * nodeLb[j];
            }
            if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                double frac = xLp[j] - Math.floor(xLp[j]);
                if (frac > 5e-4 && frac < 1.0 - 5e-4) {
                    hasFracInt = true;
                }
            }
        }
        if (!hasFracInt) {
            return;
        }

        // Try scaling by |a_k| for integer variables (fractional first, then other integer scales; up to 6 unique scales)
        double[] triedScales = new double[6];
        int trials = 0;
        for (int pass = 0; pass < 2 && trials < 6; pass++) {
            for (int s = 0; s < len && trials < 6; s++) {
                int js = cols[s];
                if (model.varType[js] == MipModel.VAR_CONTINUOUS) {
                    continue;
                }
                double frac = xLp[js] - Math.floor(xLp[js]);
                boolean isFrac = (frac > 0.02 && frac < 0.98);
                if ((pass == 0) != isFrac) {
                    continue;
                }
                double scale = Math.abs(vals[s]);
                if (scale < 1e-8) {
                    continue;
                }
                boolean dup = false;
                for (int t = 0; t < trials; t++) {
                    if (Math.abs(triedScales[t] - scale) <= 1e-9 * scale) {
                        dup = true;
                        break;
                    }
                }
                if (dup) {
                    continue;
                }
                triedScales[trials++] = scale;

                double bHat = bPrime / scale;
                double f0 = bHat - Math.floor(bHat);
                if (f0 < 1e-4 || f0 > 1.0 - 1e-4) {
                    continue;
                }
                double floorB = Math.floor(bHat);
                double oneMinusF0 = 1.0 - f0;

                int nzCount = 0;
                double cutRhs = floorB;

                for (int k = 0; k < len; k++) {
                    int j = cols[k];
                    double a = (rowSign * vals[k]) * (complemented[k] ? -1.0 : 1.0);
                    double aHat = a / scale;
                    double alpha;
                    if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                        double fl = Math.floor(aHat);
                        double fj = aHat - fl;
                        alpha = fl + Math.max(0.0, fj - f0) / oneMinusF0;
                    } else {
                        alpha = (aHat < 0.0) ? (aHat / oneMinusF0) : 0.0;
                    }
                    if (Math.abs(alpha) <= 1e-13) {
                        continue;
                    }
                    if (complemented[k]) {
                        // alpha * (ub - x) -> -alpha * x, rhs += -alpha * ub
                        if (!inNz[j]) {
                            inNz[j] = true;
                            nzIdx[nzCount++] = j;
                            denseCut[j] = -alpha;
                        } else {
                            denseCut[j] -= alpha;
                        }
                        cutRhs -= alpha * nodeUb[j];
                    } else {
                        // alpha * (x - lb) -> alpha * x, rhs += alpha * lb
                        if (!inNz[j]) {
                            inNz[j] = true;
                            nzIdx[nzCount++] = j;
                            denseCut[j] = alpha;
                        } else {
                            denseCut[j] += alpha;
                        }
                        cutRhs += alpha * nodeLb[j];
                    }
                }

                Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.MIR, xLp, minEfficacy);
                clearDense(nzCount);
                if (cut != null) {
                    out.add(cut);
                }
            }
        }
    }

    /**
     * Exact Marchand-Wolsey bound-substitution c-MIR: substitutes Variable Upper Bounds
     * (x_j = c_j * z_j - s_j, s_j >= 0) on continuous variables prior to MIR rounding.
     * Essential for fixed-charge network flow, facility location, and Big-M models where
     * demand rows contain continuous flow variables linked to binary setup variables.
     */
    private void tryVubMirOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        int len = cols.length;
        // Quick scan: check if row has at least one eligible continuous VUB variable
        boolean anyVub = false;
        for (int k = 0; k < len; k++) {
            int j = cols[k];
            if (model.varType[j] == MipModel.VAR_CONTINUOUS && vubByCol[j] != null) {
                anyVub = true;
                break;
            }
        }
        if (!anyVub) {
            return;
        }

        // Partition terms into:
        // - merged integer/binary terms (intCols, intVals)
        // - non-VUB continuous terms (contCols, contVals, contComp)
        // - VUB slack terms s_j = c_j * z_j - x_j >= 0 with coefficient -a_k (vubContCol, vubBinCol, vubCoeff, vubSlackA)
        int[] intCols = new int[len];
        double[] intVals = new double[len];
        int intCount = 0;

        int[] contCols = new int[len];
        double[] contVals = new double[len];
        boolean[] contComp = new boolean[len];
        int contCount = 0;

        int[] vubContCol = new int[len];
        int[] vubBinCol = new int[len];
        double[] vubCoeff = new double[len];
        double[] vubSlackA = new double[len];
        int vubSubCount = 0;

        double bPrime = rhs;

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            double a = rowSign * vals[k];
            if (Math.abs(a) <= 1e-13) {
                continue;
            }
            if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                // Accumulate integer variable into intCols/intVals
                int pos = -1;
                for (int p = 0; p < intCount; p++) {
                    if (intCols[p] == j) {
                        pos = p;
                        break;
                    }
                }
                if (pos >= 0) {
                    intVals[pos] += a;
                } else {
                    intCols[intCount] = j;
                    intVals[intCount] = a;
                    intCount++;
                }
                continue;
            }

            // Continuous variable: decide among LB, UB, and VUB (x_j = c_j * z_j - s_j, s_j >= 0)
            Presolver.VubInfo vub = vubByCol[j];
            boolean useVub = false;
            double cEff = 0.0;
            if (vub != null && Math.abs(vub.constant) <= 1e-9 && vub.coeff > 1e-12
                    && nodeLb[j] >= -1e-9
                    && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                cEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
                if (cEff > 1e-12) {
                    double sLb = xLp[j] - nodeLb[j];
                    double sUb = Double.isInfinite(nodeUb[j]) ? Double.POSITIVE_INFINITY : (nodeUb[j] - xLp[j]);
                    double sVub = Math.max(0.0, cEff * xLp[vub.binVar] - xLp[j]);
                    if (a < 0.0) {
                        // Prefer VUB on ties (e.g. x_j = 0, z_j = 0) so slack gets +(-a) > 0 -> 0 in MIR
                        if (sVub <= sLb + 1e-6 && sVub <= sUb + 1e-6) {
                            useVub = true;
                        }
                    } else {
                        // Positive coefficient: use VUB when strictly tighter than constant bounds
                        if (sVub < sLb - 1e-6 && sVub < sUb - 1e-6) {
                            useVub = true;
                        }
                    }
                }
            }

            if (useVub) {
                int z = vub.binVar;
                double az = a * cEff;
                int pos = -1;
                for (int p = 0; p < intCount; p++) {
                    if (intCols[p] == z) {
                        pos = p;
                        break;
                    }
                }
                if (pos >= 0) {
                    intVals[pos] += az;
                } else {
                    intCols[intCount] = z;
                    intVals[intCount] = az;
                    intCount++;
                }
                // Slack s_j = cEff * z - x_j >= 0 enters with coefficient (-a)
                vubContCol[vubSubCount] = j;
                vubBinCol[vubSubCount] = z;
                vubCoeff[vubSubCount] = cEff;
                vubSlackA[vubSubCount] = -a;
                vubSubCount++;
            } else {
                boolean finLb = !Double.isInfinite(nodeLb[j]);
                boolean finUb = !Double.isInfinite(nodeUb[j]);
                if (!finLb && !finUb) {
                    return;
                }
                boolean comp;
                if (finLb && finUb) {
                    comp = (nodeUb[j] - xLp[j]) < (xLp[j] - nodeLb[j]);
                } else {
                    comp = !finLb;
                }
                if (comp) {
                    bPrime -= a * nodeUb[j];
                } else {
                    bPrime -= a * nodeLb[j];
                }
                contCols[contCount] = j;
                contVals[contCount] = comp ? -a : a;
                contComp[contCount] = comp;
                contCount++;
            }
        }

        if (vubSubCount == 0 || intCount == 0) {
            return;
        }

        // Shift/complement merged integer variables and check fractionality (allow small Big-M fracs >= 1e-5)
        boolean[] intComp = new boolean[intCount];
        double[] intShiftedA = new double[intCount];
        boolean hasFracInt = false;
        double maxNegScale = 0.0;

        for (int p = 0; p < intCount; p++) {
            int j = intCols[p];
            double a = intVals[p];
            if (Math.abs(a) <= 1e-13) {
                intShiftedA[p] = 0.0;
                continue;
            }
            boolean finLb = !Double.isInfinite(nodeLb[j]);
            boolean finUb = !Double.isInfinite(nodeUb[j]);
            if (!finLb && !finUb) {
                return;
            }
            boolean comp;
            if (finLb && finUb) {
                comp = (nodeUb[j] - xLp[j]) < (xLp[j] - nodeLb[j]);
            } else {
                comp = !finLb;
            }
            intComp[p] = comp;
            if (comp) {
                bPrime -= a * nodeUb[j];
                intShiftedA[p] = -a;
            } else {
                bPrime -= a * nodeLb[j];
                intShiftedA[p] = a;
            }
            if (intShiftedA[p] < -1e-12 && -intShiftedA[p] > maxNegScale) {
                maxNegScale = -intShiftedA[p];
            }
            double frac = xLp[j] - Math.floor(xLp[j]);
            if (frac > 1e-5 && frac < 1.0 - 1e-5) {
                hasFracInt = true;
            }
        }
        if (!hasFracInt) {
            return;
        }

        // Collect up to 8 distinct candidate scales:
        // 1) maxNegScale first when bPrime < -1e-7 (yields strongest set-covering/cut-set MIR!)
        // 2) fractional integer variable scales, then remaining integer scales
        double[] triedScales = new double[8];
        int trials = 0;
        if (bPrime < -1e-7 && maxNegScale > 1e-8) {
            triedScales[trials++] = maxNegScale;
        }
        for (int pass = 0; pass < 2 && trials < 8; pass++) {
            for (int p = 0; p < intCount && trials < 8; p++) {
                double sc = Math.abs(intShiftedA[p]);
                if (sc < 1e-8) {
                    continue;
                }
                int j = intCols[p];
                double frac = xLp[j] - Math.floor(xLp[j]);
                boolean isFrac = (frac > 1e-5 && frac < 1.0 - 1e-5);
                if ((pass == 0) != isFrac) {
                    continue;
                }
                boolean dup = false;
                for (int t = 0; t < trials; t++) {
                    if (Math.abs(triedScales[t] - sc) <= 1e-9 * sc) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    triedScales[trials++] = sc;
                }
            }
        }

        for (int t = 0; t < trials; t++) {
            double scale = triedScales[t];
            double bHat = bPrime / scale;
            double floorB = Math.floor(bHat);
            double f0 = bHat - floorB;
            if (f0 < 1e-6 || f0 > 1.0 - 1e-6) {
                continue;
            }
            double oneMinusF0 = 1.0 - f0;

            int nzCount = 0;
            double cutRhs = floorB;

            // 1) Integer/binary terms
            for (int p = 0; p < intCount; p++) {
                double aSh = intShiftedA[p];
                if (Math.abs(aSh) <= 1e-13) {
                    continue;
                }
                double aHat = aSh / scale;
                double fl = Math.floor(aHat);
                double fj = aHat - fl;
                double alpha = fl + ((fj > f0) ? ((fj - f0) / oneMinusF0) : 0.0);
                if (Math.abs(alpha) <= 1e-13) {
                    continue;
                }
                int j = intCols[p];
                if (intComp[p]) {
                    if (!inNz[j]) {
                        inNz[j] = true;
                        nzIdx[nzCount++] = j;
                        denseCut[j] = -alpha;
                    } else {
                        denseCut[j] -= alpha;
                    }
                    cutRhs -= alpha * nodeUb[j];
                } else {
                    if (!inNz[j]) {
                        inNz[j] = true;
                        nzIdx[nzCount++] = j;
                        denseCut[j] = alpha;
                    } else {
                        denseCut[j] += alpha;
                    }
                    cutRhs += alpha * nodeLb[j];
                }
            }

            // 2) Non-VUB continuous terms
            for (int p = 0; p < contCount; p++) {
                double aHat = contVals[p] / scale;
                if (aHat >= 0.0) {
                    continue;
                }
                double alpha = aHat / oneMinusF0; // strictly negative
                if (Math.abs(alpha) <= 1e-13) {
                    continue;
                }
                int j = contCols[p];
                if (contComp[p]) {
                    if (!inNz[j]) {
                        inNz[j] = true;
                        nzIdx[nzCount++] = j;
                        denseCut[j] = -alpha;
                    } else {
                        denseCut[j] -= alpha;
                    }
                    cutRhs -= alpha * nodeUb[j];
                } else {
                    if (!inNz[j]) {
                        inNz[j] = true;
                        nzIdx[nzCount++] = j;
                        denseCut[j] = alpha;
                    } else {
                        denseCut[j] += alpha;
                    }
                    cutRhs += alpha * nodeLb[j];
                }
            }

            // 3) VUB slack terms s_j = c_j * z_j - x_j >= 0 (non-zero in MIR only when vubSlackA < 0, i.e. orig a > 0)
            for (int p = 0; p < vubSubCount; p++) {
                double aHat = vubSlackA[p] / scale;
                if (aHat >= 0.0) {
                    continue;
                }
                double alphaS = aHat / oneMinusF0; // strictly negative
                if (Math.abs(alphaS) <= 1e-13) {
                    continue;
                }
                // alphaS * (c_j * z_j - x_j) = (alphaS * c_j) * z_j + (-alphaS) * x_j
                int z = vubBinCol[p];
                double cz = alphaS * vubCoeff[p];
                if (!inNz[z]) {
                    inNz[z] = true;
                    nzIdx[nzCount++] = z;
                    denseCut[z] = cz;
                } else {
                    denseCut[z] += cz;
                }
                int j = vubContCol[p];
                double cx = -alphaS;
                if (!inNz[j]) {
                    inNz[j] = true;
                    nzIdx[nzCount++] = j;
                    denseCut[j] = cx;
                } else {
                    denseCut[j] += cx;
                }
            }

            Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.MIR, xLp, minEfficacy);
            clearDense(nzCount);
            if (cut != null) {
                out.add(cut);
            }
        }
    }

    private void generateCoverCuts(double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        for (int i = 0; i < model.numRows; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 3 || cols.length > 200) {
                continue;
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                tryCoverOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                tryCoverOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
        }
    }

    private void tryCoverOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        int len = cols.length;
        double cap = rhs;
        int binCount = 0;
        int[] bCols = new int[len];
        double[] bWeights = new double[len];
        boolean[] bComp = new boolean[len];
        double[] bValLp = new double[len];

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            double a = rowSign * vals[k];
            if (model.varType[j] == MipModel.VAR_BINARY && nodeLb[j] >= -1e-9 && nodeUb[j] <= 1.0 + 1e-9
                    && nodeUb[j] - nodeLb[j] > 0.5) {
                if (a > 1e-9) {
                    bCols[binCount] = j;
                    bWeights[binCount] = a;
                    bComp[binCount] = false;
                    bValLp[binCount] = xLp[j];
                    binCount++;
                } else if (a < -1e-9) {
                    // a * x = a * (1 - x') = a - a * x' -> -a * x' <= cap - a
                    bCols[binCount] = j;
                    bWeights[binCount] = -a;
                    bComp[binCount] = true;
                    bValLp[binCount] = 1.0 - xLp[j];
                    cap -= a;
                    binCount++;
                }
            } else {
                // Relax non-binary term to its minimum contribution
                if (a > 0.0) {
                    if (Double.isInfinite(nodeLb[j])) return;
                    cap -= a * nodeLb[j];
                } else if (a < 0.0) {
                    if (Double.isInfinite(nodeUb[j])) return;
                    cap -= a * nodeUb[j];
                }
            }
        }

        if (binCount < 3 || cap <= 1e-9) {
            return;
        }

        // Pass 0: Standard greedy cover sorted by (1 - x'_j) / w_j ascending
        Integer[] order0 = new Integer[binCount];
        double minW = Double.POSITIVE_INFINITY;
        double maxW = 0.0;
        for (int k = 0; k < binCount; k++) {
            order0[k] = k;
            if (bWeights[k] < minW) minW = bWeights[k];
            if (bWeights[k] > maxW) maxW = bWeights[k];
        }
        Arrays.sort(order0, new Comparator<Integer>() {
            @Override
            public int compare(Integer i1, Integer i2) {
                double s1 = (1.0 - bValLp[i1]) / bWeights[i1];
                double s2 = (1.0 - bValLp[i2]) / bWeights[i2];
                return Double.compare(s1, s2);
            }
        });
        tryCoverWithOrder(bCols, bWeights, bComp, bValLp, binCount, cap, order0, false, xLp, minEfficacy, out);

        // Pass 1: High-rank small/medium-item cover lifted by heavy items (Gu-Nemhauser-Savelsbergh)
        // Always run on heterogeneous knapsack rows with heavy items (w >= 0.5*cap), independent of Pass 0
        if (binCount <= 64 && maxW >= 0.5 * cap - 1e-9 && maxW > minW + 1e-9) {
            Integer[] order1 = new Integer[binCount];
            for (int k = 0; k < binCount; k++) {
                order1[k] = k;
            }
            final double capThresh = cap - 1e-9;
            Arrays.sort(order1, new Comparator<Integer>() {
                @Override
                public int compare(Integer i1, Integer i2) {
                    boolean h1 = bWeights[i1] >= capThresh;
                    boolean h2 = bWeights[i2] >= capThresh;
                    if (h1 != h2) {
                        return h1 ? 1 : -1;
                    }
                    int c = Double.compare(bValLp[i2], bValLp[i1]);
                    if (c != 0) return c;
                    return Double.compare(bWeights[i2], bWeights[i1]);
                }
            });
            tryCoverWithOrder(bCols, bWeights, bComp, bValLp, binCount, cap, order1, true, xLp, minEfficacy, out);
        }
    }

    private void tryCoverWithOrder(int[] bCols, double[] bWeights, boolean[] bComp, double[] bValLp,
            int binCount, double cap, Integer[] order, boolean liftHeavyFirst,
            double[] xLp, double minEfficacy, List<Cut> out) {
        boolean[] inCover = new boolean[binCount];
        double weightSum = 0.0;
        double lpSum = 0.0;
        int coverSize = 0;
        for (int t = 0; t < binCount; t++) {
            int k = order[t];
            inCover[k] = true;
            weightSum += bWeights[k];
            lpSum += bValLp[k];
            coverSize++;
            if (weightSum > cap + 1e-9) {
                break;
            }
        }
        if (weightSum <= cap + 1e-9) {
            return;
        }

        // Make cover minimal by dropping redundant elements in reverse order
        for (int t = binCount - 1; t >= 0; t--) {
            int k = order[t];
            if (inCover[k] && weightSum - bWeights[k] > cap + 1e-9) {
                inCover[k] = false;
                weightSum -= bWeights[k];
                lpSum -= bValLp[k];
                coverSize--;
            }
        }
        if (coverSize < 2) {
            return;
        }

        int maxVal = coverSize - 1;
        // Post-lifting check: allow lifting even when unlifted cover is not yet violated
        // as long as maxVal <= 30 and outside items with positive LP value can lift it past maxVal
        if (lpSum <= maxVal + 1e-4) {
            if (maxVal > 30 || lpSum <= maxVal - 1.5) {
                return;
            }
            boolean anyOutPos = false;
            for (int k = 0; k < binCount; k++) {
                if (!inCover[k] && bValLp[k] > 1e-4) {
                    anyOutPos = true;
                    break;
                }
            }
            if (!anyOutPos) {
                return;
            }
        }

        // Sequential lifting via value-indexed DP (max value V <= 60)
        int[] liftedCoeff = new int[binCount];
        for (int k = 0; k < binCount; k++) {
            if (inCover[k]) {
                liftedCoeff[k] = 1;
            }
        }

        double liftedLpSum = lpSum;
        if (maxVal <= 60) {
            double[] minW = new double[maxVal + 1];
            Arrays.fill(minW, Double.POSITIVE_INFINITY);
            minW[0] = 0.0;
            for (int k = 0; k < binCount; k++) {
                if (inCover[k]) {
                    double wk = bWeights[k];
                    for (int v = maxVal; v >= 1; v--) {
                        if (minW[v - 1] + wk < minW[v]) {
                            minW[v] = minW[v - 1] + wk;
                        }
                    }
                }
            }

            Integer[] liftSeq = order;
            if (liftHeavyFirst) {
                liftSeq = Arrays.copyOf(order, binCount);
                Arrays.sort(liftSeq, new Comparator<Integer>() {
                    @Override
                    public int compare(Integer i1, Integer i2) {
                        int c = Double.compare(bWeights[i2], bWeights[i1]);
                        if (c != 0) return c;
                        return Double.compare(bValLp[i2], bValLp[i1]);
                    }
                });
            }

            for (int t = 0; t < binCount; t++) {
                int k = liftSeq[t];
                if (inCover[k]) {
                    continue;
                }
                double wk = bWeights[k];
                if (wk > cap + 1e-9) {
                    continue;
                }
                int bestV = 0;
                double limit = cap - wk + 1e-9;
                for (int v = maxVal; v >= 0; v--) {
                    if (minW[v] <= limit) {
                        bestV = v;
                        break;
                    }
                }
                int ak = maxVal - bestV;
                if (ak > 0) {
                    liftedCoeff[k] = ak;
                    liftedLpSum += ak * bValLp[k];
                    for (int v = maxVal; v >= ak; v--) {
                        if (minW[v - ak] + wk < minW[v]) {
                            minW[v] = minW[v - ak] + wk;
                        }
                    }
                }
            }
        }

        if (liftedLpSum <= maxVal + 1e-4) {
            return;
        }

        // Assemble cut in original x-space
        int nzCount = 0;
        double cutRhs = maxVal;
        for (int k = 0; k < binCount; k++) {
            int coeff = liftedCoeff[k];
            if (coeff == 0) {
                continue;
            }
            int j = bCols[k];
            double c = bComp[k] ? -coeff : coeff;
            if (bComp[k]) {
                cutRhs -= coeff;
            }
            if (!inNz[j]) {
                inNz[j] = true;
                nzIdx[nzCount++] = j;
                denseCut[j] = c;
            } else {
                denseCut[j] += c;
            }
        }

        Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.COVER, xLp, minEfficacy);
        clearDense(nzCount);
        if (cut != null) {
            out.add(cut);
        }
    }

    /**
     * Exact GF(2) Gaussian Elimination Zero-Half (1/2-Chvatal-Gomory) cut separator
     * (Koster-Zymolka-Kutschka / Caprara-Fischetti).
     * Operates on pure-integer rows with integer coefficients and bounds, using compressed
     * 64-bit bitsets and greedy sign-cancellation on equality rows for sparse, high-efficacy cuts.
     */
    private void generateZeroHalfCuts(double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, boolean isRoot, List<Cut> out) {
        int m = model.numRows;
        int n = model.numVars;
        if (m < 2 || n == 0) {
            return;
        }

        // Quick scan: check if any pure-integer row exists
        int intRowCnt = 0;
        for (int i = 0; i < m; i++) {
            if (isIntRow[i]) {
                intRowCnt++;
            }
        }
        if (intRowCnt < 2) {
            return;
        }

        boolean[] validVar = new boolean[n];
        boolean[] comp = new boolean[n];
        double[] zLp = new double[n];
        int[] bndPar = new int[n];

        for (int j = 0; j < n; j++) {
            if (model.varType[j] == MipModel.VAR_CONTINUOUS) {
                continue;
            }
            boolean finL = !Double.isInfinite(nodeLb[j]) && Math.abs(nodeLb[j] - Math.rint(nodeLb[j])) <= 1e-9;
            boolean finU = !Double.isInfinite(nodeUb[j]) && Math.abs(nodeUb[j] - Math.rint(nodeUb[j])) <= 1e-9;
            if (!finL && !finU) {
                continue;
            }
            validVar[j] = true;
            if (finL && finU) {
                if ((nodeUb[j] - xLp[j]) < (xLp[j] - nodeLb[j])) {
                    comp[j] = true;
                    zLp[j] = Math.max(0.0, nodeUb[j] - xLp[j]);
                    bndPar[j] = (int) (Math.round(nodeUb[j]) & 1L);
                } else {
                    zLp[j] = Math.max(0.0, xLp[j] - nodeLb[j]);
                    bndPar[j] = (int) (Math.round(nodeLb[j]) & 1L);
                }
            } else if (finL) {
                zLp[j] = Math.max(0.0, xLp[j] - nodeLb[j]);
                bndPar[j] = (int) (Math.round(nodeLb[j]) & 1L);
            } else {
                comp[j] = true;
                zLp[j] = Math.max(0.0, nodeUb[j] - xLp[j]);
                bndPar[j] = (int) (Math.round(nodeUb[j]) & 1L);
            }
        }

        // Collect candidate pure-integer row sides with slack < 0.98
        final int maxCandCap = isRoot ? 256 : 128;
        int[] candRowIdx = new int[Math.min(2 * intRowCnt, 2048)];
        double[] candSign = new double[candRowIdx.length];
        double[] candRhs = new double[candRowIdx.length];
        double[] candSlack = new double[candRowIdx.length];
        boolean[] candIsEq = new boolean[candRowIdx.length];
        int candTotal = 0;

        for (int i = 0; i < m && candTotal < candRowIdx.length; i++) {
            if (!isIntRow[i]) continue;
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 2 || cols.length > 200) continue;
            boolean okRow = true;
            double act = 0.0;
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                if (!validVar[j]) {
                    okRow = false;
                    break;
                }
                act += vals[k] * xLp[j];
            }
            if (!okRow) continue;

            boolean finL = !Double.isInfinite(model.rowLhs[i]);
            boolean finR = !Double.isInfinite(model.rowRhs[i]);
            boolean isEq = finL && finR && Math.abs(model.rowRhs[i] - model.rowLhs[i]) <= 1e-9;

            if (finR) {
                double sl = model.rowRhs[i] - act;
                if (sl >= -1e-6 && sl < 0.98) {
                    candRowIdx[candTotal] = i;
                    candSign[candTotal] = 1.0;
                    candRhs[candTotal] = model.rowRhs[i];
                    candSlack[candTotal] = Math.max(0.0, sl);
                    candIsEq[candTotal] = isEq;
                    candTotal++;
                }
            }
            if (!isEq && finL && candTotal < candRowIdx.length) {
                double sl = act - model.rowLhs[i];
                if (sl >= -1e-6 && sl < 0.98) {
                    candRowIdx[candTotal] = i;
                    candSign[candTotal] = -1.0;
                    candRhs[candTotal] = -model.rowLhs[i];
                    candSlack[candTotal] = Math.max(0.0, sl);
                    candIsEq[candTotal] = false;
                    candTotal++;
                }
            }
        }
        if (candTotal < 2) {
            return;
        }

        // Sort candidates by slack ascending and cap at maxCandCap (<= 256)
        Integer[] candOrder = new Integer[candTotal];
        for (int c = 0; c < candTotal; c++) candOrder[c] = c;
        Arrays.sort(candOrder, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                int cmp = Double.compare(candSlack[a], candSlack[b]);
                if (cmp != 0) return cmp;
                return Integer.compare(model.rowColIdx[candRowIdx[a]].length, model.rowColIdx[candRowIdx[b]].length);
            }
        });
        int R = Math.min(candTotal, maxCandCap);

        // Compress active odd variables in the top R candidate rows to local indices 0..nAct-1 (cap 1024)
        int[] varToLocal = new int[n];
        Arrays.fill(varToLocal, -1);
        int[] localToVar = new int[Math.min(n, 1024)];
        int nAct = 0;

        int[] selRow = new int[R];
        double[] selSign = new double[R];
        double[] selRhs = new double[R];
        double[] selSlack = new double[R];
        boolean[] selIsEq = new boolean[R];
        int selCnt = 0;

        for (int idx = 0; idx < R; idx++) {
            int c = candOrder[idx];
            int ri = candRowIdx[c];
            int[] cols = model.rowColIdx[ri];
            double[] vals = model.rowVal[ri];
            boolean fits = true;
            int needed = 0;
            for (int k = 0; k < cols.length; k++) {
                long ai = Math.round(vals[k]);
                if ((ai & 1L) != 0L && varToLocal[cols[k]] < 0) {
                    needed++;
                }
            }
            if (nAct + needed > localToVar.length) {
                fits = false;
            }
            if (!fits) continue;
            for (int k = 0; k < cols.length; k++) {
                long ai = Math.round(vals[k]);
                int j = cols[k];
                if ((ai & 1L) != 0L && varToLocal[j] < 0) {
                    varToLocal[j] = nAct;
                    localToVar[nAct++] = j;
                }
            }
            selRow[selCnt] = ri;
            selSign[selCnt] = candSign[c];
            selRhs[selCnt] = candRhs[c];
            selSlack[selCnt] = candSlack[c];
            selIsEq[selCnt] = candIsEq[c];
            selCnt++;
        }
        if (selCnt < 2 || nAct == 0) {
            return;
        }

        int varWords = (nAct + 63) >>> 6;
        int combWords = (selCnt + 63) >>> 6; // <= 4
        long[][] oddBits = new long[selCnt][varWords];
        long[][] combBits = new long[selCnt][combWords];
        int[] rhsPar = new int[selCnt];
        double[] curSlack = new double[selCnt];
        int[] combPop = new int[selCnt];

        for (int r = 0; r < selCnt; r++) {
            int ri = selRow[r];
            int[] cols = model.rowColIdx[ri];
            double[] vals = model.rowVal[ri];
            int rp = (int) (Math.round(selRhs[r]) & 1L);
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                long ai = Math.round(selSign[r] * vals[k]);
                if ((ai & 1L) != 0L) {
                    int lv = varToLocal[j];
                    oddBits[r][lv >>> 6] |= (1L << (lv & 63));
                    rp ^= bndPar[j];
                }
            }
            rhsPar[r] = rp;
            combBits[r][r >>> 6] = 1L << (r & 63);
            combPop[r] = 1;
            curSlack[r] = selSlack[r];
        }

        // Order active local variables with zLp > 1e-4 by zLp descending (eliminate fractional vars first!)
        Integer[] elimList = new Integer[nAct];
        int elimCnt = 0;
        for (int lv = 0; lv < nAct; lv++) {
            if (zLp[localToVar[lv]] > 1e-4) {
                elimList[elimCnt++] = lv;
            }
        }
        Arrays.sort(elimList, 0, elimCnt, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Double.compare(zLp[localToVar[b]], zLp[localToVar[a]]);
            }
        });

        boolean[] pivoted = new boolean[selCnt];
        int maxElim = Math.min(elimCnt, 256);
        for (int ei = 0; ei < maxElim; ei++) {
            int lv = elimList[ei];
            int wIdx = lv >>> 6;
            long mask = 1L << (lv & 63);

            int piv = -1;
            double bestSl = Double.POSITIVE_INFINITY;
            int bestPop = Integer.MAX_VALUE;
            for (int r = 0; r < selCnt; r++) {
                if (!pivoted[r] && (oddBits[r][wIdx] & mask) != 0L) {
                    double sl = curSlack[r];
                    int pop = combPop[r];
                    if (sl < bestSl - 1e-4 || (Math.abs(sl - bestSl) <= 1e-4 && pop < bestPop)) {
                        bestSl = sl;
                        bestPop = pop;
                        piv = r;
                    }
                }
            }
            if (piv < 0) continue;
            pivoted[piv] = true;
            long[] pOdd = oddBits[piv];
            long[] pComb = combBits[piv];
            int pRhs = rhsPar[piv];
            double pSl = curSlack[piv];

            for (int r = 0; r < selCnt; r++) {
                if (r != piv && (oddBits[r][wIdx] & mask) != 0L && curSlack[r] + pSl < 0.98) {
                    for (int w = 0; w < varWords; w++) {
                        oddBits[r][w] ^= pOdd[w];
                    }
                    int newPop = 0;
                    for (int w = 0; w < combWords; w++) {
                        combBits[r][w] ^= pComb[w];
                        newPop += Long.bitCount(combBits[r][w]);
                    }
                    rhsPar[r] ^= pRhs;
                    combPop[r] = newPop;
                    curSlack[r] += pSl;
                }
            }
        }

        // Reconstruct violated Zero-Half cuts using exact integer floorDiv(a, 2) and greedy equality sign-cancellation
        double[] aggDense = new double[n];
        int[] aggIdx = new int[n];
        boolean[] aggIn = new boolean[n];
        int emitted = 0;
        int maxEmit = isRoot ? 40 : 12;
        int[] eqRowsBuf = new int[selCnt];

        for (int r = 0; r < selCnt && emitted < maxEmit; r++) {
            if (rhsPar[r] != 1 || combPop[r] == 0) continue;

            // Quick exact slack sum check over selected rows
            double slSum = 0.0;
            int aggCnt = 0;
            int eqCnt = 0;
            double rhsSum = 0.0;

            for (int w = 0; w < combWords; w++) {
                long bits = combBits[r][w];
                while (bits != 0L) {
                    int b = Long.numberOfTrailingZeros(bits);
                    bits &= (bits - 1L);
                    int idx = (w << 6) + b;
                    slSum += selSlack[idx];
                    if (selIsEq[idx]) {
                        eqRowsBuf[eqCnt++] = idx;
                    } else {
                        int ri = selRow[idx];
                        double sgn = selSign[idx];
                        rhsSum += selRhs[idx];
                        int[] cols = model.rowColIdx[ri];
                        double[] vals = model.rowVal[ri];
                        for (int k = 0; k < cols.length; k++) {
                            int j = cols[k];
                            if (!aggIn[j]) {
                                aggIn[j] = true;
                                aggIdx[aggCnt++] = j;
                                aggDense[j] = sgn * vals[k];
                            } else {
                                aggDense[j] += sgn * vals[k];
                            }
                        }
                    }
                }
            }

            if (slSum < 0.96) {
                // Accumulate equality rows with greedy sign-cancellation to keep cut sparse & high-efficacy
                for (int t = 0; t < eqCnt; t++) {
                    int idx = eqRowsBuf[t];
                    int ri = selRow[idx];
                    int[] cols = model.rowColIdx[ri];
                    double[] vals = model.rowVal[ri];
                    double sgn = 1.0;
                    if (aggCnt > 0) {
                        double l1Plus = 0.0;
                        double l1Minus = 0.0;
                        for (int k = 0; k < cols.length; k++) {
                            double cur = aggIn[cols[k]] ? aggDense[cols[k]] : 0.0;
                            l1Plus += Math.abs(cur + vals[k]);
                            l1Minus += Math.abs(cur - vals[k]);
                        }
                        if (l1Minus < l1Plus) {
                            sgn = -1.0;
                        }
                    }
                    rhsSum += sgn * selRhs[idx];
                    for (int k = 0; k < cols.length; k++) {
                        int j = cols[k];
                        if (!aggIn[j]) {
                            aggIn[j] = true;
                            aggIdx[aggCnt++] = j;
                            aggDense[j] = sgn * vals[k];
                        } else {
                            aggDense[j] += sgn * vals[k];
                        }
                    }
                }

                // Shift to z >= 0, apply exact integer floor(a / 2) and floor(b / 2), unshift to x
                boolean safeInt = true;
                double bTilde = rhsSum;
                for (int p = 0; p < aggCnt; p++) {
                    int j = aggIdx[p];
                    double a = aggDense[j];
                    if (Math.abs(a) > 1e7) {
                        safeInt = false;
                        break;
                    }
                    if (Math.abs(a) > 1e-11) {
                        bTilde -= a * (comp[j] ? nodeUb[j] : nodeLb[j]);
                    }
                }
                if (safeInt && Math.abs(bTilde) <= 1e12 && Math.abs(bTilde - Math.rint(bTilde)) <= 1e-6) {
                    long bInt = Math.round(bTilde);
                    double cutRhs = (double) Math.floorDiv(bInt, 2L);
                    int nzCount = 0;
                    for (int p = 0; p < aggCnt; p++) {
                        int j = aggIdx[p];
                        double a = aggDense[j];
                        if (Math.abs(a) <= 1e-11) continue;
                        double aTilde = comp[j] ? -a : a;
                        if (Math.abs(aTilde - Math.rint(aTilde)) > 1e-6) {
                            safeInt = false;
                            break;
                        }
                        long cZ = Math.floorDiv(Math.round(aTilde), 2L);
                        if (cZ == 0L) continue;
                        double coeff = comp[j] ? -(double) cZ : (double) cZ;
                        if (comp[j]) {
                            cutRhs -= cZ * nodeUb[j];
                        } else {
                            cutRhs += cZ * nodeLb[j];
                        }
                        if (!inNz[j]) {
                            inNz[j] = true;
                            nzIdx[nzCount++] = j;
                            denseCut[j] = coeff;
                        } else {
                            denseCut[j] += coeff;
                        }
                    }
                    if (safeInt && nzCount > 0) {
                        Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.MIR, xLp, minEfficacy);
                        if (cut != null) {
                            out.add(cut);
                            emitted++;
                        }
                    }
                    clearDense(nzCount);
                }
            }

            // Clear sparse accumulator
            for (int p = 0; p < aggCnt; p++) {
                int j = aggIdx[p];
                aggDense[j] = 0.0;
                aggIn[j] = false;
            }
        }
    }

    /**
     * Exact Bipartite Double-Cover Dijkstra Odd-Cycle separator on ConflictGraph
     * (Gerards-Schrijver / Grotschel-Lovasz-Schrijver).
     * Finds shortest odd closed walks with total edge weight sum(1 - lit_u - lit_v) < 1,
     * emitting exact 1/2-CG cuts sum_{t=0}^{2k} lit(l_t) <= k.
     */
    private void generateOddCycleCuts(double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, List<Cut> out) {
        int n = model.numVars;
        int numStates = 4 * n; // state = (lit << 1) | parity
        List<Integer> seeds = new ArrayList<>();
        for (int v = 0; v < n; v++) {
            if (model.varType[v] != MipModel.VAR_BINARY || nodeUb[v] - nodeLb[v] < 0.5) {
                continue;
            }
            double x = xLp[v];
            if (x > 1e-4 && x < 1.0 - 1e-4) {
                if (conflictGraph.getNeighbors(2 * v).length >= 2) {
                    seeds.add(2 * v);
                }
                if (conflictGraph.getNeighbors(2 * v + 1).length >= 2) {
                    seeds.add(2 * v + 1);
                }
            }
        }
        if (seeds.isEmpty()) {
            return;
        }
        Collections.sort(seeds, new Comparator<Integer>() {
            @Override
            public int compare(Integer l1, Integer l2) {
                return Double.compare(litVal(l2, xLp), litVal(l1, xLp));
            }
        });

        double[] dist = new double[numStates];
        int[] parent = new int[numStates];
        int[] hopsArr = new int[numStates];
        int[] stamp = new int[numStates];
        int curStamp = 0;
        Set<String> seenKeys = new HashSet<>();
        int maxSeeds = Math.min(48, seeds.size());
        int emitted = 0;

        PriorityQueue<long[]> pq = new PriorityQueue<>(64, new Comparator<long[]>() {
            @Override
            public int compare(long[] a, long[] b) {
                return Long.compare(a[0], b[0]);
            }
        });

        for (int si = 0; si < maxSeeds && emitted < 24; si++) {
            int s = seeds.get(si);
            int startState = s << 1;
            int targetState = startState | 1;
            curStamp++;
            pq.clear();

            stamp[startState] = curStamp;
            dist[startState] = 0.0;
            parent[startState] = -1;
            hopsArr[startState] = 0;
            pq.add(new long[] { Double.doubleToRawLongBits(0.0), startState });

            boolean found = false;
            while (!pq.isEmpty()) {
                long[] top = pq.poll();
                double d = Double.longBitsToDouble(top[0]);
                int st = (int) top[1];
                if (d > dist[st] + 1e-12) {
                    continue;
                }
                if (st == targetState) {
                    found = true;
                    break;
                }
                int hops = hopsArr[st];
                if (hops >= 11) {
                    continue;
                }
                int u = st >>> 1;
                int nextPar = (st & 1) ^ 1;
                double vu = litVal(u, xLp);
                int[] nb = conflictGraph.getNeighbors(u);
                for (int k = 0; k < nb.length; k++) {
                    int w = nb[k];
                    int wv = w >>> 1;
                    if (nodeUb[wv] - nodeLb[wv] < 0.5) {
                        continue;
                    }
                    double ew = 1.0 - vu - litVal(w, xLp);
                    if (ew < 0.0) ew = 0.0;
                    double nd = d + ew;
                    if (nd >= 1.0 - 1e-3) {
                        continue;
                    }
                    int nst = (w << 1) | nextPar;
                    if (stamp[nst] != curStamp || nd < dist[nst] - 1e-12) {
                        stamp[nst] = curStamp;
                        dist[nst] = nd;
                        parent[nst] = st;
                        hopsArr[nst] = hops + 1;
                        pq.add(new long[] { Double.doubleToRawLongBits(nd), nst });
                    }
                }
            }

            if (!found) {
                continue;
            }
            int len = hopsArr[targetState];
            if (len < 3 || (len & 1) == 0) {
                continue;
            }
            int[] cycLits = new int[len];
            int cur = targetState;
            for (int p = 0; p < len; p++) {
                cycLits[p] = cur >>> 1;
                cur = parent[cur];
            }
            int[] sortedLits = Arrays.copyOf(cycLits, len);
            Arrays.sort(sortedLits);
            String key = Arrays.toString(sortedLits);
            if (!seenKeys.add(key)) {
                continue;
            }

            int nzCount = 0;
            double cutRhs = (len - 1) / 2;
            for (int p = 0; p < len; p++) {
                int lit = cycLits[p];
                int var = lit >>> 1;
                boolean isComp = (lit & 1) == 1;
                double coeff = isComp ? -1.0 : 1.0;
                if (isComp) {
                    cutRhs -= 1.0;
                }
                if (!inNz[var]) {
                    inNz[var] = true;
                    nzIdx[nzCount++] = var;
                    denseCut[var] = coeff;
                } else {
                    denseCut[var] += coeff;
                }
            }
            Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.CLIQUE, xLp, minEfficacy);
            clearDense(nzCount);
            if (cut != null) {
                out.add(cut);
                emitted++;
            }
        }
    }

    /**
     * Separates violated Kaibel-Pfetsch Packing Orbitope shift inequalities:
     *   x_{i, k} - sum_{q = k - 1}^{i - 1} x_{q, k - 1} <= 0   (1 <= k < K, k <= i < m).
     */
    private void generateOrbitopeCuts(double[] xLp, double minEfficacy, List<Cut> out) {
        int emitted = 0;
        for (int oi = 0; oi < packingOrbitopes.size() && emitted < 48; oi++) {
            int[][] orb = packingOrbitopes.get(oi);
            int mp = orb.length;
            if (mp < 2) continue;
            int K = orb[0].length;
            for (int k = 1; k < K && emitted < 48; k++) {
                double prefixSum = 0.0;
                int maxRow = Math.min(mp, k + 32);
                for (int i = k; i < maxRow && emitted < 48; i++) {
                    int prevVar = orb[i - 1][k - 1];
                    if (prevVar >= 0) {
                        prefixSum += xLp[prevVar];
                    }
                    if (prefixSum >= 1.0 - 1e-4) {
                        break;
                    }
                    int curVar = orb[i][k];
                    if (curVar < 0) continue;
                    if (xLp[curVar] - prefixSum > 1e-4) {
                        int nzCount = 0;
                        inNz[curVar] = true;
                        nzIdx[nzCount++] = curVar;
                        denseCut[curVar] = 1.0;
                        for (int q = k - 1; q < i; q++) {
                            int pv = orb[q][k - 1];
                            if (pv >= 0) {
                                if (!inNz[pv]) {
                                    inNz[pv] = true;
                                    nzIdx[nzCount++] = pv;
                                    denseCut[pv] = -1.0;
                                } else {
                                    denseCut[pv] -= 1.0;
                                }
                            }
                        }
                        Cut cut = buildValidatedCut(nzCount, 0.0, Cut.CutType.CLIQUE, xLp, minEfficacy);
                        clearDense(nzCount);
                        if (cut != null) {
                            out.add(cut);
                            emitted++;
                        }
                    }
                }
            }
        }
    }

    private void generateCliqueCuts(double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        int n = model.numVars;
        List<Integer> fracLits = new ArrayList<>();
        for (int j = 0; j < n; j++) {
            if (model.varType[j] != MipModel.VAR_BINARY || nodeUb[j] - nodeLb[j] < 0.5) {
                continue;
            }
            double x = xLp[j];
            if (x > 1e-4 && x < 1.0 - 1e-4) {
                fracLits.add(2 * j);
                fracLits.add(2 * j + 1);
            }
        }
        if (fracLits.size() < 2) {
            return;
        }
        Collections.sort(fracLits, new Comparator<Integer>() {
            @Override
            public int compare(Integer l1, Integer l2) {
                double v1 = litVal(l1, xLp);
                double v2 = litVal(l2, xLp);
                return Double.compare(v2, v1);
            }
        });

        int tries = Math.min(20, fracLits.size());
        for (int s = 0; s < tries; s++) {
            int seed = fracLits.get(s);
            List<Integer> clique = new ArrayList<>();
            clique.add(seed);
            double sum = litVal(seed, xLp);

            int[] nb = conflictGraph.getNeighbors(seed);
            // Sort neighbors by LP value descending
            Integer[] nbObj = new Integer[nb.length];
            for (int k = 0; k < nb.length; k++) {
                nbObj[k] = nb[k];
            }
            Arrays.sort(nbObj, new Comparator<Integer>() {
                @Override
                public int compare(Integer l1, Integer l2) {
                    return Double.compare(litVal(l2, xLp), litVal(l1, xLp));
                }
            });

            for (int k = 0; k < nbObj.length; k++) {
                int cand = nbObj[k];
                int var = cand >> 1;
                if (nodeUb[var] - nodeLb[var] < 0.5) {
                    continue;
                }
                if (litVal(cand, xLp) <= 1e-6) {
                    continue;
                }
                boolean allConflict = true;
                for (int c = 0; c < clique.size(); c++) {
                    if (!conflictGraph.areConflicting(cand, clique.get(c))) {
                        allConflict = false;
                        break;
                    }
                }
                if (allConflict) {
                    clique.add(cand);
                    sum += litVal(cand, xLp);
                }
            }

            if (clique.size() >= 2 && sum > 1.0 + 1e-4) {
                int nzCount = 0;
                double cutRhs = 1.0;
                for (int c = 0; c < clique.size(); c++) {
                    int lit = clique.get(c);
                    int var = lit >> 1;
                    boolean comp = (lit & 1) == 1;
                    double coeff = comp ? -1.0 : 1.0;
                    if (comp) {
                        cutRhs -= 1.0;
                    }
                    if (!inNz[var]) {
                        inNz[var] = true;
                        nzIdx[nzCount++] = var;
                        denseCut[var] = coeff;
                    } else {
                        denseCut[var] += coeff;
                    }
                }
                Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.CLIQUE, xLp, minEfficacy);
                clearDense(nzCount);
                if (cut != null) {
                    out.add(cut);
                }
            }
        }
    }

    private static double litVal(int lit, double[] xLp) {
        int var = lit >> 1;
        return ((lit & 1) == 0) ? xLp[var] : (1.0 - xLp[var]);
    }

    private void generateFlowCoverCuts(double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        for (int i = 0; i < model.numRows; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 2 || cols.length > 150) {
                continue;
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                tryFlowCoverOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                tryReverseFlowCoverOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                tryFlowCoverOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
                tryReverseFlowCoverOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
        }
    }

    private void tryFlowCoverOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        // Generalized flow cover (C+, N-): supports both inflow (a > 0, VUB y <= u*z)
        // and nonnegative outflow terms (a < 0, y >= 0, kept directly on LHS even if ub == +inf)
        int len = cols.length;
        List<Integer> flowIdx = new ArrayList<>();
        List<Integer> negKeepIdx = new ArrayList<>();
        double adjRhs = rhs;

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubByCol[j];
            if (a > 1e-9 && vub != null && Math.abs(vub.constant) <= 1e-9 && nodeLb[j] >= -1e-9
                    && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                flowIdx.add(k);
            } else if (a > 0.0) {
                if (Double.isInfinite(nodeLb[j])) return;
                adjRhs -= a * nodeLb[j];
            } else if (a < 0.0) {
                if (nodeLb[j] >= -1e-9) {
                    // Keep nonnegative outflow term directly on LHS: strictly tighter and handles ub == +inf
                    negKeepIdx.add(k);
                } else if (!Double.isInfinite(nodeUb[j])) {
                    adjRhs -= a * nodeUb[j];
                } else if (vub != null && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                    adjRhs -= a * vub.coeff;
                } else {
                    return;
                }
            }
        }

        if (flowIdx.isEmpty() || adjRhs <= 1e-9) {
            return;
        }

        // Single-arc Big-M flow covers: if a_j * u_j > adjRhs, then a_j * x_j - adjRhs * z_j + sum_{N-} a_k x_k <= 0
        double negLpSum = 0.0;
        for (int t = 0; t < negKeepIdx.size(); t++) {
            int k = negKeepIdx.get(t);
            negLpSum += (rowSign * vals[k]) * xLp[cols[k]];
        }
        int singleEmitted = 0;
        for (int t = 0; t < flowIdx.size() && singleEmitted < 4; t++) {
            int k = flowIdx.get(t);
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubByCol[j];
            double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
            double mj = a * uEff;
            if (mj > adjRhs + 1e-6) {
                int z = vub.binVar;
                double lhsCheck = a * xLp[j] - adjRhs * xLp[z] + negLpSum;
                if (lhsCheck > 1e-4 * (1.0 + adjRhs)) {
                    int nzCount = 0;
                    inNz[j] = true;
                    nzIdx[nzCount++] = j;
                    denseCut[j] = a;
                    if (!inNz[z]) {
                        inNz[z] = true;
                        nzIdx[nzCount++] = z;
                        denseCut[z] = -adjRhs;
                    } else {
                        denseCut[z] -= adjRhs;
                    }
                    for (int q = 0; q < negKeepIdx.size(); q++) {
                        int nk = negKeepIdx.get(q);
                        int nj = cols[nk];
                        double na = rowSign * vals[nk];
                        if (!inNz[nj]) {
                            inNz[nj] = true;
                            nzIdx[nzCount++] = nj;
                            denseCut[nj] = na;
                        } else {
                            denseCut[nj] += na;
                        }
                    }
                    Cut sCut = buildValidatedCut(nzCount, 0.0, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
                    clearDense(nzCount);
                    if (sCut != null) {
                        out.add(sCut);
                        singleEmitted++;
                    }
                }
            }
        }

        if (flowIdx.size() < 2) {
            return;
        }

        // Sort positive VUB flow vars by fractional binary z^* descending
        Collections.sort(flowIdx, new Comparator<Integer>() {
            @Override
            public int compare(Integer k1, Integer k2) {
                int z1 = vubByCol[cols[k1]].binVar;
                int z2 = vubByCol[cols[k2]].binVar;
                return Double.compare(xLp[z2], xLp[z1]);
            }
        });

        List<Integer> cover = new ArrayList<>();
        double mSum = 0.0;
        for (int t = 0; t < flowIdx.size(); t++) {
            int k = flowIdx.get(t);
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubByCol[j];
            double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
            double mj = a * uEff;
            cover.add(k);
            mSum += mj;
            if (mSum > adjRhs + 1e-6) {
                break;
            }
        }
        double lambda = mSum - adjRhs;
        if (lambda <= 1e-6) {
            return;
        }

        // Minimalize cover by dropping redundant elements with largest xLp last -> smallest z* first
        for (int t = cover.size() - 1; t >= 0 && cover.size() > 1; t--) {
            int k = cover.get(t);
            int j = cols[k];
            Presolver.VubInfo vub = vubByCol[j];
            double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
            double mj = (rowSign * vals[k]) * uEff;
            if (mSum - mj > adjRhs + 1e-6) {
                cover.remove(t);
                mSum -= mj;
            }
        }
        lambda = mSum - adjRhs;
        if (lambda <= 1e-6) {
            return;
        }

        // Valid generalized flow cover cut:
        // sum_{j in C+} (a_j y_j + max(0, m_j - lambda)*(1 - z_j)) + sum_{k in N-} a_k y_k <= adjRhs
        int nzCount = 0;
        double cutRhs = adjRhs;
        for (int t = 0; t < cover.size(); t++) {
            int k = cover.get(t);
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubByCol[j];
            double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
            double mj = a * uEff;
            double coeffZ = Math.max(0.0, mj - lambda);

            if (!inNz[j]) {
                inNz[j] = true;
                nzIdx[nzCount++] = j;
                denseCut[j] = a;
            } else {
                denseCut[j] += a;
            }
            if (coeffZ > 1e-12) {
                int z = vub.binVar;
                if (!inNz[z]) {
                    inNz[z] = true;
                    nzIdx[nzCount++] = z;
                    denseCut[z] = -coeffZ;
                } else {
                    denseCut[z] -= coeffZ;
                }
                cutRhs -= coeffZ;
            }
        }
        for (int t = 0; t < negKeepIdx.size(); t++) {
            int k = negKeepIdx.get(t);
            int j = cols[k];
            double a = rowSign * vals[k]; // negative
            if (!inNz[j]) {
                inNz[j] = true;
                nzIdx[nzCount++] = j;
                denseCut[j] = a;
            } else {
                denseCut[j] += a;
            }
        }

        Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
        clearDense(nzCount);
        if (cut != null) {
            out.add(cut);
        }
    }

    /**
     * Demand-side (Reverse) Flow Cover / Residual Capacity cut for rows with negative RHS
     * in <= form: sum_{j in N+} (-a_j) x_j >= D + sum_{k in N-} a_k x_k (D = -rhs > 0).
     * For any C+ subset of VUB-backed binary variables with mu = D - sum_{z not in C+} M_z > 0:
     *   sum_{z in C+} min(M_z, mu) * z >= mu  <=>  -sum_{z in C+} min(M_z, mu) * z <= -mu.
     */
    private void tryReverseFlowCoverOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        if (rhs >= -1e-9) {
            return;
        }
        int len = cols.length;
        double demand = -rhs; // strictly > 0: sum_{a<0} (-a)*x_j >= demand + sum_{a>0} a*x_j

        // 1) Exact Mixed (l, S) / Demand-Flow Cover separation (Barany-Van Roy-Wolsey):
        // Works even when some positive inflow/stock variables (e.g. S_{t-1}) have NO VUB and ub = +inf!
        // For sum_{N+novub} a_j x_j + sum_{N+vub} a_j x_j >= D (all a_j > 0, x_j >= 0):
        //   sum_{S} a_j x_j + sum_{k not in S} min(m_k, D) * y_k >= D.
        // Optimal separation at (xLp): put k in S iff a_k * xLp[k] < min(m_k, D) * xLp[y_k].
        {
            double mixDemand = -rhs;
            boolean mixOk = true;
            int mixVubChosen = 0;
            int mixNz = 0;
            for (int k = 0; k < len; k++) {
                int j = cols[k];
                double a = rowSign * vals[k];
                if (a > 1e-12) {
                    if (Double.isInfinite(nodeLb[j])) {
                        mixOk = false;
                        break;
                    }
                    mixDemand += a * nodeLb[j];
                } else if (a < -1e-12) {
                    if (nodeLb[j] < -1e-9) {
                        mixOk = false;
                        break;
                    }
                }
            }
            if (mixOk && mixDemand > 1e-6) {
                for (int k = 0; k < len; k++) {
                    int j = cols[k];
                    double a = rowSign * vals[k];
                    if (a >= -1e-12) {
                        continue;
                    }
                    double posA = -a;
                    Presolver.VubInfo vub = vubByCol[j];
                    boolean useBin = false;
                    double cap = 0.0;
                    int z = -1;
                    if (vub != null && Math.abs(vub.constant) <= 1e-9 && vub.coeff > 1e-12
                            && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                        double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
                        if (uEff > 1e-12) {
                            cap = Math.min(posA * uEff, mixDemand);
                            z = vub.binVar;
                            if (cap * xLp[z] <= posA * xLp[j] - 1e-9) {
                                useBin = true;
                            }
                        }
                    }
                    if (useBin) {
                        mixVubChosen++;
                        if (!inNz[z]) {
                            inNz[z] = true;
                            nzIdx[mixNz++] = z;
                            denseCut[z] = -cap;
                        } else {
                            denseCut[z] = Math.max(-mixDemand, denseCut[z] - cap);
                        }
                    } else {
                        if (!inNz[j]) {
                            inNz[j] = true;
                            nzIdx[mixNz++] = j;
                            denseCut[j] = -posA;
                        } else {
                            denseCut[j] -= posA;
                        }
                    }
                }
                if (mixVubChosen > 0 && mixNz > 0) {
                    Cut mixCut = buildValidatedCut(mixNz, -mixDemand, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
                    clearDense(mixNz);
                    if (mixCut != null) {
                        out.add(mixCut);
                    }
                } else {
                    clearDense(mixNz);
                }
            }
        }

        int[] binVars = new int[len];
        double[] binCap = new double[len];
        int binCount = 0;

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            double a = rowSign * vals[k];
            if (a > 1e-12) {
                // Outflow term on RHS (>= demand + a * x_j >= demand + a * nodeLb[j])
                if (Double.isInfinite(nodeLb[j])) {
                    return;
                }
                demand += a * nodeLb[j];
            } else if (a < -1e-12) {
                double posA = -a;
                Presolver.VubInfo vub = vubByCol[j];
                if (vub != null && Math.abs(vub.constant) <= 1e-9 && vub.coeff > 1e-12
                        && nodeLb[j] >= -1e-9
                        && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                    double uEff = Double.isInfinite(nodeUb[j]) ? vub.coeff : Math.min(vub.coeff, nodeUb[j]);
                    if (uEff <= 1e-12) {
                        continue;
                    }
                    int z = vub.binVar;
                    double capAdd = posA * uEff;
                    int pos = -1;
                    for (int p = 0; p < binCount; p++) {
                        if (binVars[p] == z) {
                            pos = p;
                            break;
                        }
                    }
                    if (pos >= 0) {
                        binCap[pos] += capAdd;
                    } else {
                        binVars[binCount] = z;
                        binCap[binCount] = capAdd;
                        binCount++;
                    }
                } else if (model.varType[j] == MipModel.VAR_BINARY
                        && nodeLb[j] >= -1e-9 && nodeUb[j] <= 1.0 + 1e-9) {
                    int pos = -1;
                    for (int p = 0; p < binCount; p++) {
                        if (binVars[p] == j) {
                            pos = p;
                            break;
                        }
                    }
                    if (pos >= 0) {
                        binCap[pos] += posA;
                    } else {
                        binVars[binCount] = j;
                        binCap[binCount] = posA;
                        binCount++;
                    }
                } else if (!Double.isInfinite(nodeUb[j])) {
                    demand -= posA * nodeUb[j];
                } else {
                    return;
                }
            }
        }

        if (binCount == 0 || demand <= 1e-6) {
            return;
        }

        // Sort binary variables by xLp[z] descending so we can peel off near-1 variables into N+ \ C+
        Integer[] order = new Integer[binCount];
        for (int p = 0; p < binCount; p++) {
            order[p] = p;
        }
        Arrays.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer p1, Integer p2) {
                return Double.compare(xLp[binVars[p2]], xLp[binVars[p1]]);
            }
        });

        // Try start = 0 (full C+) and peeling near-1 variables (xLp[z] > 0.5) while residual mu > 1e-6
        double mu = demand;
        int emitted = 0;
        for (int start = 0; start < binCount && emitted < 2; start++) {
            if (start > 0) {
                int peeled = order[start - 1];
                if (xLp[binVars[peeled]] < 0.5) {
                    break;
                }
                mu -= binCap[peeled];
                if (mu <= 1e-6) {
                    break;
                }
            }
            int nzCount = 0;
            for (int t = start; t < binCount; t++) {
                int p = order[t];
                int z = binVars[p];
                double c = Math.min(binCap[p], mu);
                if (c > 1e-12) {
                    inNz[z] = true;
                    nzIdx[nzCount++] = z;
                    denseCut[z] = -c;
                }
            }
            Cut cut = buildValidatedCut(nzCount, -mu, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
            clearDense(nzCount);
            if (cut != null) {
                out.add(cut);
                emitted++;
            }
        }
    }

    /**
     * Detects multi-period lot-sizing / inventory balance chains, both standard:
     *   S_{k-1} + sum_{j in P_k} a_j x_j + (extra non-VUB >= 0) - S_k >= d_k  (d_k >= 0)
     * and with backlogging:
     *   S_{k-1} - S_k - B_{k-1} + B_k + sum_{j in P_k} a_j x_j + (extra >= 0) >= d_k.
     */
    private List<LotSizingChain> detectLotSizingChains() {
        int m = model.numRows;
        int n = model.numVars;
        if (m < 2 || n == 0) {
            return Collections.emptyList();
        }
        LotSizingRow[] candidates = new LotSizingRow[m];
        int[] negOwner = new int[n];
        int[] posOwner = new int[n];
        Arrays.fill(negOwner, -1); // -2 = ambiguous (multiple rows)
        Arrays.fill(posOwner, -1);

        for (int i = 0; i < m; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            int len = cols.length;
            if (len < 2 || len > 12) {
                continue;
            }
            // Try >= lhs (sgn = +1, d = lhs) and <= rhs (sgn = -1, d = -rhs)
            LotSizingRow parsed = null;
            for (int side = 0; side < 2 && parsed == null; side++) {
                double sgn, d;
                if (side == 0) {
                    if (Double.isInfinite(model.rowLhs[i])) continue;
                    sgn = 1.0;
                    d = model.rowLhs[i];
                } else {
                    if (Double.isInfinite(model.rowRhs[i])) continue;
                    sgn = -1.0;
                    d = -model.rowRhs[i];
                }
                if (d < -1e-9) {
                    continue;
                }
                int[] negCols = new int[2];
                int negCnt = 0;
                int vCnt = 0, pCnt = 0;
                int[] vCols = new int[len];
                double[] vCoeffs = new double[len];
                int[] pCols = new int[len];
                double[] pCoeffs = new double[len];
                boolean ok = true;

                for (int k = 0; k < len; k++) {
                    int j = cols[k];
                    double a = sgn * vals[k];
                    if (Math.abs(a) <= 1e-13) continue;
                    if (model.varType[j] != MipModel.VAR_CONTINUOUS || model.lb[j] < -1e-9) {
                        ok = false;
                        break;
                    }
                    Presolver.VubInfo vub = vubByCol[j];
                    if (a > 1e-12) {
                        if (vub != null && Math.abs(vub.constant) <= 1e-9 && vub.coeff > 1e-12) {
                            vCols[vCnt] = j;
                            vCoeffs[vCnt] = a;
                            vCnt++;
                        } else {
                            pCols[pCnt] = j;
                            pCoeffs[pCnt] = a;
                            pCnt++;
                        }
                    } else if (a < -1e-12) {
                        if (vub == null && Math.abs(a + 1.0) <= 1e-9 && negCnt < 2) {
                            negCols[negCnt++] = j;
                        } else {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok && vCnt > 0 && (negCnt > 0 || pCnt > 0)) {
                    parsed = new LotSizingRow(
                            i, Arrays.copyOf(negCols, negCnt),
                            Arrays.copyOf(vCols, vCnt), Arrays.copyOf(vCoeffs, vCnt),
                            Arrays.copyOf(pCols, pCnt), Arrays.copyOf(pCoeffs, pCnt),
                            Math.max(0.0, d));
                }
            }
            if (parsed != null) {
                candidates[i] = parsed;
                for (int k = 0; k < parsed.negCols.length; k++) {
                    int s = parsed.negCols[k];
                    negOwner[s] = (negOwner[s] == -1) ? i : -2;
                }
                for (int k = 0; k < parsed.posCols.length; k++) {
                    if (Math.abs(parsed.posCoeffs[k] - 1.0) <= 1e-9) {
                        int s = parsed.posCols[k];
                        posOwner[s] = (posOwner[s] == -1) ? i : -2;
                    }
                }
            }
        }

        // First: detect paired backlogging edges between rows (r1, r2):
        //   vS has (-1 in r1, +1 in r2) AND vB has (+1 in r1, -1 in r2)
        int[] biNb1 = new int[m];
        int[] biNb2 = new int[m];
        int[] biStock1 = new int[m];
        int[] biStock2 = new int[m];
        int[] biBack1 = new int[m];
        int[] biBack2 = new int[m];
        int[] biDeg = new int[m];
        Arrays.fill(biNb1, -1);
        Arrays.fill(biNb2, -1);

        for (int v = 0; v < n; v++) {
            int r1 = negOwner[v];
            int r2 = posOwner[v];
            if (r1 < 0 || r2 < 0 || r1 == r2) continue;
            // Check if there is a reverse unit variable vB with (-1 in r2, +1 in r1)
            LotSizingRow row2 = candidates[r2];
            int vBack = -1;
            for (int k = 0; k < row2.negCols.length; k++) {
                int candB = row2.negCols[k];
                if (posOwner[candB] == r1) {
                    vBack = candB;
                    break;
                }
            }
            if (vBack >= 0 && r1 < r2) {
                if (biDeg[r1] == 0) {
                    biNb1[r1] = r2; biStock1[r1] = v; biBack1[r1] = vBack; biDeg[r1] = 1;
                } else if (biDeg[r1] == 1 && biNb1[r1] != r2) {
                    biNb2[r1] = r2; biStock2[r1] = v; biBack2[r1] = vBack; biDeg[r1] = 2;
                } else if (biNb1[r1] != r2 && biNb2[r1] != r2) {
                    biDeg[r1] = 3;
                }
                if (biDeg[r2] == 0) {
                    biNb1[r2] = r1; biStock1[r2] = vBack; biBack1[r2] = v; biDeg[r2] = 1;
                } else if (biDeg[r2] == 1 && biNb1[r2] != r1) {
                    biNb2[r2] = r1; biStock2[r2] = vBack; biBack2[r2] = v; biDeg[r2] = 2;
                } else if (biNb1[r2] != r1 && biNb2[r2] != r1) {
                    biDeg[r2] = 3;
                }
            }
        }

        List<LotSizingChain> chains = new ArrayList<>();
        boolean[] visited = new boolean[m];

        // Extract backlogging chains starting from degree-1 endpoints
        for (int i = 0; i < m; i++) {
            if (candidates[i] == null || visited[i] || biDeg[i] != 1) {
                continue;
            }
            List<LotSizingRow> chRows = new ArrayList<>();
            List<Integer> chStock = new ArrayList<>();
            List<Integer> chBack = new ArrayList<>();
            int prev = -1;
            int cur = i;
            chStock.add(-1);
            while (cur >= 0 && !visited[cur] && chRows.size() < 120) {
                visited[cur] = true;
                chRows.add(candidates[cur]);
                int nxt = -1;
                int sVar = -1;
                int bVar = -1;
                if (biDeg[cur] <= 2) {
                    if (biNb1[cur] >= 0 && biNb1[cur] != prev) {
                        nxt = biNb1[cur]; sVar = biStock1[cur]; bVar = biBack1[cur];
                    } else if (biNb2[cur] >= 0 && biNb2[cur] != prev) {
                        nxt = biNb2[cur]; sVar = biStock2[cur]; bVar = biBack2[cur];
                    }
                }
                if (nxt >= 0 && !visited[nxt] && biDeg[nxt] <= 2 && chRows.size() < 120) {
                    chBack.add(bVar);
                    chStock.add(sVar);
                    prev = cur;
                    cur = nxt;
                } else {
                    chBack.add(-1);
                    break;
                }
            }
            if (chRows.size() >= 2) {
                int L = chRows.size();
                LotSizingRow[] rArr = chRows.toArray(new LotSizingRow[0]);
                int[] sArr = new int[L];
                int[] bArr = new int[L];
                for (int k = 0; k < L; k++) {
                    sArr[k] = chStock.get(k);
                    bArr[k] = chBack.get(k);
                }
                chains.add(new LotSizingChain(rArr, sArr, bArr, true));
            }
        }

        // Second: extract standard (no-backlogging) directed inventory chains on remaining unvisited rows
        int[] nextRow = new int[m];
        int[] prevRow = new int[m];
        int[] linkInStock = new int[m];
        Arrays.fill(nextRow, -1);
        Arrays.fill(prevRow, -1);
        Arrays.fill(linkInStock, -1);

        for (int i = 0; i < m; i++) {
            LotSizingRow row = candidates[i];
            if (row == null || visited[i] || row.negCols.length > 1) continue;
            for (int k = 0; k < row.posCols.length; k++) {
                if (Math.abs(row.posCoeffs[k] - 1.0) <= 1e-9) {
                    int sVar = row.posCols[k];
                    int pr = negOwner[sVar];
                    if (pr >= 0 && pr != i && !visited[pr] && candidates[pr].negCols.length == 1 && nextRow[pr] == -1) {
                        nextRow[pr] = i;
                        prevRow[i] = pr;
                        linkInStock[i] = sVar;
                        break;
                    }
                }
            }
        }

        for (int i = 0; i < m; i++) {
            if (candidates[i] == null || visited[i] || prevRow[i] != -1) {
                continue;
            }
            List<LotSizingRow> chRows = new ArrayList<>();
            List<Integer> chLinks = new ArrayList<>();
            int cur = i;
            while (cur >= 0 && !visited[cur] && chRows.size() < 120) {
                visited[cur] = true;
                chRows.add(candidates[cur]);
                chLinks.add(linkInStock[cur]);
                cur = nextRow[cur];
            }
            if (chRows.size() >= 2) {
                int L = chRows.size();
                LotSizingRow[] rArr = chRows.toArray(new LotSizingRow[0]);
                int[] lArr = new int[L];
                int[] bArr = new int[L];
                Arrays.fill(bArr, -1);
                for (int k = 0; k < L; k++) {
                    lArr[k] = chLinks.get(k);
                }
                chains.add(new LotSizingChain(rArr, lArr, bArr, false));
            }
        }
        return chains;
    }

    /**
     * Exact polynomial-time separation of Barany-Van Roy-Wolsey (l, S) lot-sizing inequalities
     * (standard and backlogging) over all sub-intervals [a..b] of detected inventory chains:
     *   S_{a-1} + (B_b) + sum_{k=a..b} (extraPos_k + sum_{j in S_k} a_j x_j + sum_{j not in S_k} min(M_j, D_cap) * y_j) >= D_{a..b}.
     */
    private void generateLotSizingCuts(double[] xLp, double[] nodeLb, double[] nodeUb,
            double minEfficacy, boolean isRoot, List<Cut> out) {
        for (int ci = 0; ci < lotSizingChains.size(); ci++) {
            LotSizingChain chain = lotSizingChains.get(ci);
            LotSizingRow[] rows = chain.rows;
            int[] linkStock = chain.linkStock;
            int[] linkBacklog = chain.linkBacklog;
            boolean hasBacklog = chain.hasBacklogging;
            int L = rows.length;
            if (!isRoot && L > 24 && hasBacklog) {
                continue;
            }
            int maxSpan = isRoot ? L : Math.min(L, 12);
            double[] suf = new double[L];

            for (int b = 0; b < L; b++) {
                double acc = 0.0;
                for (int k = b; k >= 0; k--) {
                    acc += rows[k].demand;
                    suf[k] = acc;
                }
                Cut best1 = null;
                Cut best2 = null;
                int aStart = Math.max(0, b - maxSpan + 1);
                for (int a = aStart; a <= b; a++) {
                    double dAb = suf[a];
                    if (dAb <= 1e-6) {
                        continue;
                    }
                    int nzCount = 0;
                    double lhsLp = 0.0;
                    int usedBin = 0;
                    boolean validInterval = true;

                    for (int k = a; k <= b && validInterval; k++) {
                        LotSizingRow rk = rows[k];
                        int cancelledStock = (k > a) ? linkStock[k] : -1;
                        int cancelledBacklog = (hasBacklog && k < b) ? linkBacklog[k] : -1;

                        // Non-VUB positive terms (S_{a-1}, B_b, and any fixed-setup production)
                        for (int p = 0; p < rk.posCols.length; p++) {
                            int col = rk.posCols[p];
                            if (col == cancelledStock || col == cancelledBacklog) {
                                continue;
                            }
                            if (nodeLb[col] < -1e-9) {
                                validInterval = false;
                                break;
                            }
                            double coeff = rk.posCoeffs[p];
                            lhsLp += coeff * xLp[col];
                            if (!inNz[col]) {
                                inNz[col] = true;
                                nzIdx[nzCount++] = col;
                                denseCut[col] = -coeff;
                            } else {
                                denseCut[col] -= coeff;
                            }
                        }
                        if (!validInterval) {
                            break;
                        }

                        // VUB production terms: D_{k..b} (no backlogging) or D_{a..b} (with backlogging)
                        double dCap = hasBacklog ? dAb : suf[k];
                        for (int p = 0; p < rk.vubCols.length; p++) {
                            int xj = rk.vubCols[p];
                            if (nodeLb[xj] < -1e-9) {
                                validInterval = false;
                                break;
                            }
                            double cx = rk.vubCoeffs[p];
                            Presolver.VubInfo vub = vubByCol[xj];
                            boolean useBin = false;
                            double cap = 0.0;
                            int z = -1;
                            if (vub != null && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                                double uEff = Double.isInfinite(nodeUb[xj]) ? vub.coeff : Math.min(vub.coeff, nodeUb[xj]);
                                if (uEff > 1e-12) {
                                    cap = Math.min(cx * uEff, dCap);
                                    z = vub.binVar;
                                    if (cap * xLp[z] < cx * xLp[xj] - 1e-9) {
                                        useBin = true;
                                    }
                                }
                            }
                            if (useBin) {
                                usedBin++;
                                lhsLp += cap * xLp[z];
                                if (!inNz[z]) {
                                    inNz[z] = true;
                                    nzIdx[nzCount++] = z;
                                    denseCut[z] = -cap;
                                } else {
                                    denseCut[z] -= cap;
                                }
                            } else {
                                lhsLp += cx * xLp[xj];
                                if (!inNz[xj]) {
                                    inNz[xj] = true;
                                    nzIdx[nzCount++] = xj;
                                    denseCut[xj] = -cx;
                                } else {
                                    denseCut[xj] -= cx;
                                }
                            }
                        }
                    }

                    if (validInterval && usedBin > 0 && dAb - lhsLp > 1e-4 && nzCount > 0) {
                        Cut cut = buildValidatedCut(nzCount, -dAb, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
                        clearDense(nzCount);
                        if (cut != null) {
                            if (L <= 24) {
                                out.add(cut);
                            } else if (best1 == null || cut.efficacy > best1.efficacy) {
                                best2 = best1;
                                best1 = cut;
                            } else if (best2 == null || cut.efficacy > best2.efficacy) {
                                best2 = cut;
                            }
                        }
                    } else {
                        clearDense(nzCount);
                    }
                }
                if (L > 24) {
                    if (best1 != null) out.add(best1);
                    if (best2 != null) out.add(best2);
                }
            }
        }
    }

    private void clearDense(int nzCount) {
        for (int k = 0; k < nzCount; k++) {
            int j = nzIdx[k];
            denseCut[j] = 0.0;
            inNz[j] = false;
        }
    }

    private Cut buildValidatedCut(int nzCount, double cutRhs, Cut.CutType type, double[] xLp, double minEfficacy) {
        int cleanLen = 0;
        double maxAbs = 0.0;
        double minAbs = Double.POSITIVE_INFINITY;
        double normSq = 0.0;
        double lhsVal = 0.0;

        for (int k = 0; k < nzCount; k++) {
            int j = nzIdx[k];
            double v = denseCut[j];
            if (Math.abs(v) > 1e-12) {
                double av = Math.abs(v);
                if (av > maxAbs) maxAbs = av;
                if (av < minAbs) minAbs = av;
                normSq += v * v;
                lhsVal += v * xLp[j];
                cleanLen++;
            }
        }
        if (cleanLen == 0 || normSq <= 1e-24) {
            return null;
        }
        double maxRatio = (type == Cut.CutType.FLOW_COVER || type == Cut.CutType.MIR) ? 1e6 : 1e5;
        if (maxAbs / minAbs > maxRatio) {
            return null;
        }

        double norm = Math.sqrt(normSq);
        // Normalize cut to unit L2 norm for clean numerical conditioning and fast orthogonality
        double invNorm = 1.0 / norm;
        double normRhs = (cutRhs + 1e-10 * (1.0 + Math.abs(cutRhs))) * invNorm;
        double violation = lhsVal * invNorm - normRhs;
        if (violation < minEfficacy) {
            return null;
        }

        int[] cols = new int[cleanLen];
        double[] vals = new double[cleanLen];
        int p = 0;
        for (int k = 0; k < nzCount; k++) {
            int j = nzIdx[k];
            double v = denseCut[j];
            if (Math.abs(v) > 1e-12) {
                cols[p] = j;
                vals[p] = v * invNorm;
                p++;
            }
        }
        // Sort cut columns by index for deterministic inner products
        sortCutCols(cols, vals);
        return new Cut(cols, vals, normRhs, type, 1.0, violation);
    }

    private static void sortCutCols(int[] cols, double[] vals) {
        for (int i = 1; i < cols.length; i++) {
            int kc = cols[i];
            double kv = vals[i];
            int j = i - 1;
            while (j >= 0 && cols[j] > kc) {
                cols[j + 1] = cols[j];
                vals[j + 1] = vals[j];
                j--;
            }
            cols[j + 1] = kc;
            vals[j + 1] = kv;
        }
    }

    private List<Cut> selectAndFilter(List<Cut> candidates, int maxCuts, double minEfficacy) {
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        int maxAllowedDensity = Math.max(50, (int) (0.35 * model.numVars));
        int maxGmiNnz = Math.min(80, Math.max(30, (int) (0.25 * model.numVars)));
        boolean hasNonGmi = false;
        for (int i = 0; i < candidates.size(); i++) {
            Cut c = candidates.get(i);
            if (c.type != Cut.CutType.GMI && c.efficacy >= minEfficacy) {
                hasNonGmi = true;
                break;
            }
        }
        int maxGmiHardNnz = (model.numRows <= 150)
                ? (hasNonGmi ? Math.max(120, Math.min(500, (int) (0.65 * model.numVars))) : model.numVars)
                : 120;
        List<Cut> filtered = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Cut c = candidates.get(i);
            if (c.efficacy < minEfficacy) {
                continue;
            }
            if (c.type == Cut.CutType.GMI) {
                if (c.cols.length > maxGmiHardNnz) {
                    continue;
                }
                if (c.cols.length > maxGmiNnz && c.efficacy < 0.25 && (hasNonGmi || model.numRows > 150)) {
                    continue;
                }
            } else if (c.cols.length > maxAllowedDensity && c.efficacy < 0.05) {
                continue;
            }
            filtered.add(c);
        }

        // Rank by precomputed score: efficacy + 0.1 * objParallelism + 0.05 * intSupport
        int fSize = filtered.size();
        final double[] cutScores = new double[fSize];
        Integer[] order = new Integer[fSize];
        for (int i = 0; i < fSize; i++) {
            cutScores[i] = scoreCut(filtered.get(i), this.objNorm);
            order[i] = i;
        }
        Arrays.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Double.compare(cutScores[b], cutScores[a]);
            }
        });

        List<Cut> accepted = new ArrayList<>();
        int denseGmiAccepted = 0;
        for (int oi = 0; oi < fSize && accepted.size() < maxCuts; oi++) {
            Cut c = filtered.get(order[oi]);
            if (c.type == Cut.CutType.GMI && c.cols.length > 120 && denseGmiAccepted >= 8) {
                continue;
            }
            boolean tooParallel = false;
            for (int k = 0; k < accepted.size(); k++) {
                double cos = Math.abs(dotNormalizedCuts(c, accepted.get(k)));
                if (cos > config.maxCutParallelism) {
                    tooParallel = true;
                    break;
                }
            }
            if (!tooParallel) {
                accepted.add(c);
                if (c.type == Cut.CutType.GMI && c.cols.length > 120) {
                    denseGmiAccepted++;
                }
            }
        }
        return accepted;
    }

    private double scoreCut(Cut c, double objNorm) {
        double objPar = 0.0;
        int intCnt = 0;
        if (objNorm > 1e-12) {
            double dot = 0.0;
            for (int k = 0; k < c.cols.length; k++) {
                int j = c.cols[k];
                dot += c.vals[k] * model.obj[j];
                if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                    intCnt++;
                }
            }
            objPar = Math.abs(dot) / objNorm;
        } else {
            for (int k = 0; k < c.cols.length; k++) {
                if (model.varType[c.cols[k]] != MipModel.VAR_CONTINUOUS) {
                    intCnt++;
                }
            }
        }
        double intSupport = (double) intCnt / Math.max(1, c.cols.length);
        return c.efficacy + 0.1 * objPar + 0.05 * intSupport;
    }

    private static double dotNormalizedCuts(Cut a, Cut b) {
        int i = 0;
        int j = 0;
        double dot = 0.0;
        while (i < a.cols.length && j < b.cols.length) {
            int ca = a.cols[i];
            int cb = b.cols[j];
            if (ca == cb) {
                dot += a.vals[i] * b.vals[j];
                i++;
                j++;
            } else if (ca < cb) {
                i++;
            } else {
                j++;
            }
        }
        return dot;
    }
}
