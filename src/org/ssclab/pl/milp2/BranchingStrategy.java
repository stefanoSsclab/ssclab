package org.ssclab.pl.milp2;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Branching variable & constraint selection:
 * 1. SOS1 / SOS2 binary dichotomy branching
 * 2. Semicontinuous variable branching (x=0 vs x >= semiLower)
 * 3. Reliability branching (Strong Branching for unreliable vars + Pseudo-costs for reliable vars)
 */
public final class BranchingStrategy {

    public enum Action {
        BRANCH_INTEGER,
        BRANCH_SEMICONT,
        BRANCH_SOS,
        PRUNE_NODE,
        RESOLVE_TIGHTENED
    }

    public static final class BranchDecision {
        public final Action action;
        public final int varIdx;
        public final double varVal;
        public final double downBound;
        public final double upBound;
        public final double downEstimate;
        public final double upEstimate;
        public final boolean preferUpFirst;
        public final int[] sosLeftFixZero;
        public final int[] sosRightFixZero;

        private BranchDecision(Action action, int varIdx, double varVal,
                double downBound, double upBound, double downEstimate, double upEstimate,
                boolean preferUpFirst, int[] sosLeftFixZero, int[] sosRightFixZero) {
            this.action = action;
            this.varIdx = varIdx;
            this.varVal = varVal;
            this.downBound = downBound;
            this.upBound = upBound;
            this.downEstimate = downEstimate;
            this.upEstimate = upEstimate;
            this.preferUpFirst = preferUpFirst;
            this.sosLeftFixZero = sosLeftFixZero;
            this.sosRightFixZero = sosRightFixZero;
        }

        public static BranchDecision prune() {
            return new BranchDecision(Action.PRUNE_NODE, -1, 0, 0, 0, 0, 0, false, null, null);
        }

        public static BranchDecision resolveTightened(int varIdx, double newLb, double newUb) {
            return new BranchDecision(Action.RESOLVE_TIGHTENED, varIdx, 0, newLb, newUb, 0, 0, false, null, null);
        }

        public static BranchDecision branchInt(int varIdx, double val, double downUb, double upLb,
                double downEst, double upEst, boolean preferUp) {
            return new BranchDecision(Action.BRANCH_INTEGER, varIdx, val, downUb, upLb, downEst, upEst, preferUp, null, null);
        }

        public static BranchDecision branchSemi(int varIdx, double val, double upLb) {
            return new BranchDecision(Action.BRANCH_SEMICONT, varIdx, val, 0.0, upLb, 0.0, 0.0, false, null, null);
        }

        public static BranchDecision branchSos(int[] leftZero, int[] rightZero) {
            return new BranchDecision(Action.BRANCH_SOS, -1, 0, 0, 0, 0, 0, false, leftZero, rightZero);
        }
    }

    private BranchingStrategy() {
    }

    /**
     * Per-worker reusable primitive scratch buffers to eliminate per-node Integer boxing,
     * ArrayList allocations, and repeated PseudoCostTable lock acquisitions.
     */
    public static final class Scratch {
        final int[] fracVars;
        final double[] scores;
        final double[] downDeg;
        final double[] upDeg;
        final boolean[] reliable;

        public Scratch(int numVars) {
            int cap = Math.max(1, numVars);
            this.fracVars = new int[cap];
            this.scores = new double[cap];
            this.downDeg = new double[cap];
            this.upDeg = new double[cap];
            this.reliable = new boolean[cap];
        }
    }

    public static BranchDecision selectBranch(
            MipModel model,
            DualSimplexSolver solver,
            PseudoCostTable pseudoCosts,
            double[] xLp,
            double[] nodeLb,
            double[] nodeUb,
            double nodeObj,
            double globalCutoff,
            int depth,
            SolverConfig config,
            SolverStats stats) {
        return selectBranch(model, solver, pseudoCosts, xLp, nodeLb, nodeUb, nodeObj, globalCutoff, depth, config, stats, null);
    }

    public static BranchDecision selectBranch(
            MipModel model,
            DualSimplexSolver solver,
            PseudoCostTable pseudoCosts,
            double[] xLp,
            double[] nodeLb,
            double[] nodeUb,
            double nodeObj,
            double globalCutoff,
            int depth,
            SolverConfig config,
            SolverStats stats,
            Scratch scratch) {

        // 1. Check violated SOS1/SOS2 constraints first
        for (int g = 0; g < model.sosConstraints.size(); g++) {
            MipModel.SosConstraint sos = model.sosConstraints.get(g);
            BranchDecision sosDec = checkSosBranch(sos, xLp, nodeLb, nodeUb, config);
            if (sosDec != null) {
                return sosDec;
            }
        }

        // 2. Check violated Semicontinuous variables
        for (int j = 0; j < model.numVars; j++) {
            if (model.isSemicont[j]) {
                double v = xLp[j];
                if (v > config.primalTol && v < model.semiLower[j] - config.primalTol) {
                    double upLb = model.semiLower[j];
                    if (model.varType[j] != MipModel.VAR_CONTINUOUS) {
                        upLb = Math.ceil(upLb - 1e-9);
                    }
                    return BranchDecision.branchSemi(j, v, upLb);
                }
            }
        }

        // 3. Collect all fractional integer/binary variables into primitive array (zero boxing)
        if (scratch == null) {
            scratch = new Scratch(model.numVars);
        }
        final int[] fracVars = scratch.fracVars;
        int fracCount = 0;
        for (int j = 0; j < model.numVars; j++) {
            if (model.varType[j] == MipModel.VAR_CONTINUOUS) {
                continue;
            }
            if (nodeUb[j] - nodeLb[j] <= config.intTol) {
                continue;
            }
            double v = clamp(xLp[j], nodeLb[j], nodeUb[j]);
            double frac = v - Math.floor(v);
            if (frac > config.intTol && frac < 1.0 - config.intTol) {
                fracVars[fracCount++] = j;
            }
        }
        if (fracCount == 0) {
            return null; // LP solution is integer/SOS/semicont feasible!
        }

        // Fast path for single fractional variable
        if (fracCount == 1) {
            int j = fracVars[0];
            double v = clamp(xLp[j], nodeLb[j], nodeUb[j]);
            double fl = Math.floor(v);
            double cl = Math.ceil(v);
            double fDown = v - fl;
            double dEst = nodeObj + pseudoCosts.estimateDegradation(j, false, fDown);
            double uEst = nodeObj + pseudoCosts.estimateDegradation(j, true, 1.0 - fDown);
            return BranchDecision.branchInt(j, v, fl, cl, dEst, uEst, dEst > uEst);
        }

        // Single-lock snapshot of scores, degradation estimates, and reliability flags for all candidates
        final double[] cachedScores = scratch.scores;
        final double[] downDegs = scratch.downDeg;
        final double[] upDegs = scratch.upDeg;
        final boolean[] reliable = scratch.reliable;
        boolean anyUnreliable = pseudoCosts.fillCandidateSnapshot(
                fracVars, fracCount, xLp, nodeLb, nodeUb, model.obj,
                config.reliabilityThreshold, cachedScores, downDegs, upDegs, reliable);

        boolean useStrongBranching = anyUnreliable
                && config.enableStrongBranching
                && solver != null
                && model.numVars >= 4
                && stats.lpSolves.get() < config.maxSimplexes / 2;

        // Ultra-fast O(K) path when no strong branching is needed (true on ~99% of tree nodes!)
        if (!useStrongBranching) {
            int bestVar = fracVars[0];
            double bestScore = cachedScores[bestVar];
            for (int k = 1; k < fracCount; k++) {
                int j = fracVars[k];
                double s = cachedScores[j];
                if (s > bestScore) {
                    bestScore = s;
                    bestVar = j;
                }
            }
            double v = clamp(xLp[bestVar], nodeLb[bestVar], nodeUb[bestVar]);
            double fl = Math.floor(v);
            double cl = Math.ceil(v);
            double bestDownObj = nodeObj + downDegs[bestVar];
            double bestUpObj = nodeObj + upDegs[bestVar];
            return BranchDecision.branchInt(bestVar, v, fl, cl, bestDownObj, bestUpObj, bestDownObj > bestUpObj);
        }

        // Sort primitive fracVars[0..fracCount-1] descending by cachedScores (zero boxing)
        sortIndicesByScoreDesc(fracVars, 0, fracCount - 1, cachedScores);

        int bestVar = fracVars[0];
        double bestScore = -1.0;
        double bestDownObj = nodeObj;
        double bestUpObj = nodeObj;

        int maxSbCands = (depth <= 4) ? config.strongBranchCandidatesRoot : config.strongBranchCandidatesTree;
        int sbEvaluated = 0;
        int nonImproving = 0;

        for (int k = 0; k < fracCount; k++) {
            int j = fracVars[k];
            double v = clamp(xLp[j], nodeLb[j], nodeUb[j]);
            double fl = Math.floor(v);
            double cl = Math.ceil(v);
            double fDown = v - fl;
            double fUp = 1.0 - fDown;

            if (sbEvaluated < maxSbCands && !reliable[j]) {
                sbEvaluated++;
                stats.strongBranchCalls.incrementAndGet();

                DualSimplexSolver.LpResult downRes = solver.strongBranchProbe(j, nodeLb[j], fl, config.strongBranchIterLimit);
                stats.strongBranchIterations.addAndGet(downRes.iterations);

                DualSimplexSolver.LpResult upRes = solver.strongBranchProbe(j, cl, nodeUb[j], config.strongBranchIterLimit);
                stats.strongBranchIterations.addAndGet(upRes.iterations);

                boolean downFathomed = (downRes.status == DualSimplexSolver.LpStatus.INFEASIBLE)
                        || (downRes.status == DualSimplexSolver.LpStatus.OPTIMAL && downRes.objVal >= globalCutoff - 1e-9);
                boolean upFathomed = (upRes.status == DualSimplexSolver.LpStatus.INFEASIBLE)
                        || (upRes.status == DualSimplexSolver.LpStatus.OPTIMAL && upRes.objVal >= globalCutoff - 1e-9);

                if (downFathomed && upFathomed) {
                    return BranchDecision.prune();
                }
                if (downFathomed && cl > nodeLb[j] + 1e-9) {
                    nodeLb[j] = cl;
                    return BranchDecision.resolveTightened(j, cl, nodeUb[j]);
                }
                if (upFathomed && fl < nodeUb[j] - 1e-9) {
                    nodeUb[j] = fl;
                    return BranchDecision.resolveTightened(j, nodeLb[j], fl);
                }

                double degDown = (downRes.status == DualSimplexSolver.LpStatus.OPTIMAL)
                        ? Math.max(0.0, downRes.objVal - nodeObj)
                        : downDegs[j];
                double degUp = (upRes.status == DualSimplexSolver.LpStatus.OPTIMAL)
                        ? Math.max(0.0, upRes.objVal - nodeObj)
                        : upDegs[j];

                if (downRes.status == DualSimplexSolver.LpStatus.OPTIMAL) {
                    pseudoCosts.record(j, false, fDown, degDown);
                }
                if (upRes.status == DualSimplexSolver.LpStatus.OPTIMAL) {
                    pseudoCosts.record(j, true, fUp, degUp);
                }
                if (downRes.status != DualSimplexSolver.LpStatus.OPTIMAL || fDown <= 1e-6
                        || upRes.status != DualSimplexSolver.LpStatus.OPTIMAL || fUp <= 1e-6) {
                    pseudoCosts.recordStrongBranchAttempt(j);
                }

                double score = Math.max(degDown, 1e-6) * Math.max(degUp, 1e-6);
                if (score > bestScore) {
                    bestScore = score;
                    bestVar = j;
                    bestDownObj = nodeObj + degDown;
                    bestUpObj = nodeObj + degUp;
                    nonImproving = 0;
                } else {
                    nonImproving++;
                    if (nonImproving >= 4) {
                        break;
                    }
                }
            } else {
                double score = cachedScores[j];
                if (score > bestScore) {
                    bestScore = score;
                    bestVar = j;
                    bestDownObj = nodeObj + downDegs[j];
                    bestUpObj = nodeObj + upDegs[j];
                }
            }
        }

        double v = clamp(xLp[bestVar], nodeLb[bestVar], nodeUb[bestVar]);
        double fl = Math.floor(v);
        double cl = Math.ceil(v);
        boolean preferUp = bestDownObj > bestUpObj;
        return BranchDecision.branchInt(bestVar, v, fl, cl, bestDownObj, bestUpObj, preferUp);
    }

    private static void sortIndicesByScoreDesc(int[] arr, int lo, int hi, double[] scores) {
        if (hi - lo <= 16) {
            for (int i = lo + 1; i <= hi; i++) {
                int key = arr[i];
                double keyScore = scores[key];
                int j = i - 1;
                while (j >= lo && (scores[arr[j]] < keyScore || (scores[arr[j]] == keyScore && arr[j] > key))) {
                    arr[j + 1] = arr[j];
                    j--;
                }
                arr[j + 1] = key;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        int pivot = arr[mid];
        double pivotScore = scores[pivot];
        int i = lo;
        int j = hi;
        while (i <= j) {
            while (scores[arr[i]] > pivotScore || (scores[arr[i]] == pivotScore && arr[i] < pivot)) {
                i++;
            }
            while (scores[arr[j]] < pivotScore || (scores[arr[j]] == pivotScore && arr[j] > pivot)) {
                j--;
            }
            if (i <= j) {
                int tmp = arr[i];
                arr[i] = arr[j];
                arr[j] = tmp;
                i++;
                j--;
            }
        }
        if (lo < j) sortIndicesByScoreDesc(arr, lo, j, scores);
        if (i < hi) sortIndicesByScoreDesc(arr, i, hi, scores);
    }

    private static double clamp(double val, double lo, double hi) {
        if (!Double.isInfinite(lo) && val < lo) return lo;
        if (!Double.isInfinite(hi) && val > hi) return hi;
        return val;
    }

    private static BranchDecision checkSosBranch(MipModel.SosConstraint sos, double[] xLp,
            double[] nodeLb, double[] nodeUb, SolverConfig config) {
        int[] idx = sos.varIndices;
        int k = idx.length;
        int nzCount = 0;
        int firstNz = -1;
        int lastNz = -1;
        double sumNz = 0.0;
        double weightedPos = 0.0;

        for (int i = 0; i < k; i++) {
            int v = idx[i];
            double val = Math.abs(xLp[v]);
            if (val > config.primalTol) {
                nzCount++;
                if (firstNz < 0) firstNz = i;
                lastNz = i;
                sumNz += val;
                weightedPos += i * val;
            }
        }

        if (sos.type == MipModel.SOS_TYPE_1) {
            if (nzCount <= 1) {
                return null;
            }
            int split = (int) Math.floor(weightedPos / Math.max(1e-12, sumNz));
            if (split < firstNz) split = firstNz;
            if (split >= lastNz) split = lastNz - 1;

            // Left branch: fix idx[split+1 .. k-1] to 0
            // Right branch: fix idx[0 .. split] to 0
            List<Integer> leftZero = new ArrayList<>();
            List<Integer> rightZero = new ArrayList<>();
            for (int i = split + 1; i < k; i++) {
                int v = idx[i];
                if (Math.abs(nodeLb[v]) > 1e-12 || Math.abs(nodeUb[v]) > 1e-12) {
                    leftZero.add(v);
                }
            }
            for (int i = 0; i <= split; i++) {
                int v = idx[i];
                if (Math.abs(nodeLb[v]) > 1e-12 || Math.abs(nodeUb[v]) > 1e-12) {
                    rightZero.add(v);
                }
            }
            if (!leftZero.isEmpty() && !rightZero.isEmpty()) {
                return BranchDecision.branchSos(toIntArray(leftZero), toIntArray(rightZero));
            }
        } else {
            // SOS2: at most 2 adjacent nonzeros
            if (nzCount <= 2 && (nzCount < 2 || (lastNz - firstNz) <= 1)) {
                return null;
            }
            int split = (int) Math.rint(weightedPos / Math.max(1e-12, sumNz));
            if (split <= firstNz) split = firstNz + 1;
            if (split >= lastNz) split = lastNz - 1;

            // Left branch: fix idx[split+1 .. k-1] to 0
            // Right branch: fix idx[0 .. split-1] to 0
            List<Integer> leftZero = new ArrayList<>();
            List<Integer> rightZero = new ArrayList<>();
            for (int i = split + 1; i < k; i++) {
                int v = idx[i];
                if (Math.abs(nodeLb[v]) > 1e-12 || Math.abs(nodeUb[v]) > 1e-12) {
                    leftZero.add(v);
                }
            }
            for (int i = 0; i < split; i++) {
                int v = idx[i];
                if (Math.abs(nodeLb[v]) > 1e-12 || Math.abs(nodeUb[v]) > 1e-12) {
                    rightZero.add(v);
                }
            }
            if (!leftZero.isEmpty() && !rightZero.isEmpty()) {
                return BranchDecision.branchSos(toIntArray(leftZero), toIntArray(rightZero));
            }
        }
        return null;
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] res = new int[list.size()];
        for (int i = 0; i < res.length; i++) {
            res[i] = list.get(i);
        }
        return res;
    }
}
