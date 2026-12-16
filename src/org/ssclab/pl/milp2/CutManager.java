package org.ssclab.pl.milp2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Generates, validates, scores, and filters cutting planes:
 * GMI, MIR, Lifted Knapsack Cover, Clique, and Flow Cover cuts.
 */
public final class CutManager {

    private final MipModel model;
    private final SolverConfig config;
    private final Presolver.ConflictGraph conflictGraph;
    private final Map<Integer, Presolver.VubInfo> vubMap;
    private final SolverStats stats;

    private double[] alphaBuf;
    private final double[] denseCut;
    private final int[] nzIdx;
    private final boolean[] inNz;
    private final boolean[] isIntRow;

    public CutManager(MipModel model, SolverConfig config,
            Presolver.ConflictGraph conflictGraph,
            Map<Integer, Presolver.VubInfo> vubMap,
            SolverStats stats) {
        this.model = model;
        this.config = config;
        this.conflictGraph = conflictGraph;
        this.vubMap = vubMap;
        this.stats = stats;

        int maxCols = model.numVars + model.numRows + 2048;
        this.alphaBuf = new double[maxCols];
        this.denseCut = new double[model.numVars];
        this.nzIdx = new int[model.numVars];
        this.inNz = new boolean[model.numVars];
        this.isIntRow = new boolean[model.numRows];

        for (int i = 0; i < model.numRows; i++) {
            isIntRow[i] = checkRowAllInteger(i);
        }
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
        generateMirCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
        generateCoverCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
        if (conflictGraph != null && !conflictGraph.isEmpty()) {
            generateCliqueCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
        }
        if (vubMap != null && !vubMap.isEmpty()) {
            generateFlowCoverCuts(xLp, nodeLb, nodeUb, minEfficacy, candidates);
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

        for (int r = 0; r < m && generated < gmiLimit; r++) {
            int basicCol = solver.getBasicVar(r);
            if (basicCol >= n || model.varType[basicCol] == MipModel.VAR_CONTINUOUS) {
                continue;
            }
            double xb = solver.getBasicValue(r);
            double f0 = xb - Math.floor(xb);
            if (f0 < 0.02 || f0 > 0.98) {
                continue;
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

    private void generateMirCuts(double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        int n = model.numVars;
        for (int i = 0; i < model.numRows; i++) {
            int[] cols = model.rowColIdx[i];
            double[] vals = model.rowVal[i];
            if (cols.length < 2 || cols.length > 200) {
                continue;
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                tryMirOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                tryMirOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
        }
        // Keep compiler happy about n
        if (n < 0) {
            return;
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
                if (frac > 0.02 && frac < 0.98) {
                    hasFracInt = true;
                }
            }
        }
        if (!hasFracInt) {
            return;
        }

        // Try scaling by |a_k| for fractional integer variables (up to 4 scales per row)
        int trials = 0;
        for (int s = 0; s < len && trials < 4; s++) {
            int js = cols[s];
            if (model.varType[js] == MipModel.VAR_CONTINUOUS) {
                continue;
            }
            double frac = xLp[js] - Math.floor(xLp[js]);
            if (frac <= 0.02 || frac >= 0.98) {
                continue;
            }
            double scale = Math.abs(vals[s]);
            if (scale < 1e-8) {
                continue;
            }
            trials++;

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

        // Greedy cover separation: sort by (1 - x'_j) / w_j ascending (or x'_j descending)
        Integer[] order = new Integer[binCount];
        for (int k = 0; k < binCount; k++) {
            order[k] = k;
        }
        Arrays.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer i1, Integer i2) {
                double s1 = (1.0 - bValLp[i1]) / bWeights[i1];
                double s2 = (1.0 - bValLp[i2]) / bWeights[i2];
                return Double.compare(s1, s2);
            }
        });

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

        // Make cover minimal by dropping smallest-xLp redundant elements
        for (int t = binCount - 1; t >= 0; t--) {
            int k = order[t];
            if (inCover[k] && weightSum - bWeights[k] > cap + 1e-9) {
                inCover[k] = false;
                weightSum -= bWeights[k];
                lpSum -= bValLp[k];
                coverSize--;
            }
        }
        if (coverSize < 2 || lpSum <= (coverSize - 1) + 1e-4) {
            return;
        }

        // Sequential lifting via value-indexed DP (max value V <= 60)
        int[] liftedCoeff = new int[binCount];
        for (int k = 0; k < binCount; k++) {
            if (inCover[k]) {
                liftedCoeff[k] = 1;
            }
        }

        int maxVal = coverSize - 1;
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
            for (int t = 0; t < binCount; t++) {
                int k = order[t];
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
                    for (int v = maxVal; v >= ak; v--) {
                        if (minW[v - ak] + wk < minW[v]) {
                            minW[v] = minW[v - ak] + wk;
                        }
                    }
                }
            }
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
            if (cols.length < 3 || cols.length > 150) {
                continue;
            }
            if (!Double.isInfinite(model.rowRhs[i])) {
                tryFlowCoverOnRow(cols, vals, 1.0, model.rowRhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
            if (!Double.isInfinite(model.rowLhs[i])) {
                tryFlowCoverOnRow(cols, vals, -1.0, -model.rowLhs[i], xLp, nodeLb, nodeUb, minEfficacy, out);
            }
        }
    }

    private void tryFlowCoverOnRow(int[] cols, double[] vals, double rowSign, double rhs,
            double[] xLp, double[] nodeLb, double[] nodeUb, double minEfficacy, List<Cut> out) {
        // Simple generalized flow cover when all non-VUB variables are bounded below/above and VUBs have y <= u*z, y >= 0
        int len = cols.length;
        List<Integer> flowIdx = new ArrayList<>();
        double adjRhs = rhs;

        for (int k = 0; k < len; k++) {
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubMap.get(j);
            if (a > 1e-9 && vub != null && nodeLb[j] >= -1e-9
                    && nodeLb[vub.binVar] >= -1e-9 && nodeUb[vub.binVar] <= 1.0 + 1e-9) {
                flowIdx.add(k);
            } else {
                // Relax non-VUB term safely
                if (a > 0.0) {
                    if (Double.isInfinite(nodeLb[j])) return;
                    adjRhs -= a * nodeLb[j];
                } else if (a < 0.0) {
                    if (Double.isInfinite(nodeUb[j])) return;
                    adjRhs -= a * nodeUb[j];
                }
            }
        }

        if (flowIdx.size() < 2 || adjRhs <= 1e-9) {
            return;
        }

        // Sort flow vars by fractional binary z^* descending
        Collections.sort(flowIdx, new Comparator<Integer>() {
            @Override
            public int compare(Integer k1, Integer k2) {
                int z1 = vubMap.get(cols[k1]).binVar;
                int z2 = vubMap.get(cols[k2]).binVar;
                return Double.compare(xLp[z2], xLp[z1]);
            }
        });

        List<Integer> cover = new ArrayList<>();
        double mSum = 0.0;
        for (int t = 0; t < flowIdx.size(); t++) {
            int k = flowIdx.get(t);
            int j = cols[k];
            double a = rowSign * vals[k];
            double mj = a * vubMap.get(j).coeff;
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

        // Valid simple flow cover cut: sum_{j in C} (a_j y_j + max(0, m_j - lambda)*(1 - z_j)) <= adjRhs
        int nzCount = 0;
        double cutRhs = adjRhs;
        for (int t = 0; t < cover.size(); t++) {
            int k = cover.get(t);
            int j = cols[k];
            double a = rowSign * vals[k];
            Presolver.VubInfo vub = vubMap.get(j);
            double mj = a * vub.coeff;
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

        Cut cut = buildValidatedCut(nzCount, cutRhs, Cut.CutType.FLOW_COVER, xLp, minEfficacy);
        clearDense(nzCount);
        if (cut != null) {
            out.add(cut);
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
        if (maxAbs / minAbs > 1e5) {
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
        List<Cut> filtered = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Cut c = candidates.get(i);
            if (c.efficacy < minEfficacy) {
                continue;
            }
            if (c.type == Cut.CutType.GMI) {
                if (c.cols.length > 120 || (c.cols.length > maxGmiNnz && c.efficacy < 0.25)) {
                    continue;
                }
            } else if (c.cols.length > maxAllowedDensity && c.efficacy < 0.05) {
                continue;
            }
            filtered.add(c);
        }

        // Rank by score: efficacy + 0.1 * objParallelism + 0.05 * intSupport
        double objNorm = 0.0;
        for (int j = 0; j < model.numVars; j++) {
            objNorm += model.obj[j] * model.obj[j];
        }
        objNorm = Math.sqrt(objNorm);
        final double fObjNorm = objNorm;

        Collections.sort(filtered, new Comparator<Cut>() {
            @Override
            public int compare(Cut a, Cut b) {
                return Double.compare(scoreCut(b, fObjNorm), scoreCut(a, fObjNorm));
            }
        });

        List<Cut> accepted = new ArrayList<>();
        for (int i = 0; i < filtered.size() && accepted.size() < maxCuts; i++) {
            Cut c = filtered.get(i);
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
