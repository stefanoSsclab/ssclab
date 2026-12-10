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

        public static BranchDecision resolveTightened() {
            return new BranchDecision(Action.RESOLVE_TIGHTENED, -1, 0, 0, 0, 0, 0, false, null, null);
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

        // 3. Collect all fractional integer/binary variables
        List<Integer> fracVars = new ArrayList<>();
        for (int j = 0; j < model.numVars; j++) {
            if (model.varType[j] == MipModel.VAR_CONTINUOUS) {
                continue;
            }
            double v = xLp[j];
            double frac = v - Math.floor(v);
            if (frac > config.intTol && frac < 1.0 - config.intTol) {
                fracVars.add(j);
            }
        }
        if (fracVars.isEmpty()) {
            return null; // LP solution is integer/SOS/semicont feasible!
        }

        // Fast path for single fractional variable
        if (fracVars.size() == 1) {
            int j = fracVars.get(0);
            double v = xLp[j];
            double fl = Math.floor(v);
            double cl = Math.ceil(v);
            double fDown = v - fl;
            double dEst = nodeObj + pseudoCosts.estimateDegradation(j, false, fDown);
            double uEst = nodeObj + pseudoCosts.estimateDegradation(j, true, 1.0 - fDown);
            return BranchDecision.branchInt(j, v, fl, cl, dEst, uEst, dEst > uEst);
        }

        // Sort fractional variables by pseudo-cost score descending (to prioritize strong candidates)
        Collections.sort(fracVars, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                double va = xLp[a];
                double vb = xLp[b];
                double sa = pseudoCosts.score(a, va - Math.floor(va), Math.abs(model.obj[a]));
                double sb = pseudoCosts.score(b, vb - Math.floor(vb), Math.abs(model.obj[b]));
                return Double.compare(sb, sa);
            }
        });

        int bestVar = fracVars.get(0);
        double bestScore = -1.0;
        double bestDownObj = nodeObj;
        double bestUpObj = nodeObj;

        boolean useStrongBranching = config.enableStrongBranching
                && model.numVars >= 4
                && stats.lpSolves.get() < config.maxSimplexes / 2;

        int maxSbCands = (depth <= 4) ? config.strongBranchCandidatesRoot : config.strongBranchCandidatesTree;
        int sbEvaluated = 0;
        int nonImproving = 0;

        for (int k = 0; k < fracVars.size(); k++) {
            int j = fracVars.get(k);
            double v = xLp[j];
            double fl = Math.floor(v);
            double cl = Math.ceil(v);
            double fDown = v - fl;
            double fUp = 1.0 - fDown;

            if (useStrongBranching && sbEvaluated < maxSbCands && !pseudoCosts.isReliable(j, config.reliabilityThreshold)) {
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
                if (downFathomed) {
                    nodeLb[j] = Math.max(nodeLb[j], cl);
                    return BranchDecision.resolveTightened();
                }
                if (upFathomed) {
                    nodeUb[j] = Math.min(nodeUb[j], fl);
                    return BranchDecision.resolveTightened();
                }

                double degDown = (downRes.status == DualSimplexSolver.LpStatus.OPTIMAL)
                        ? Math.max(0.0, downRes.objVal - nodeObj)
                        : pseudoCosts.estimateDegradation(j, false, fDown);
                double degUp = (upRes.status == DualSimplexSolver.LpStatus.OPTIMAL)
                        ? Math.max(0.0, upRes.objVal - nodeObj)
                        : pseudoCosts.estimateDegradation(j, true, fUp);

                if (downRes.status == DualSimplexSolver.LpStatus.OPTIMAL) {
                    pseudoCosts.record(j, false, fDown, degDown);
                }
                if (upRes.status == DualSimplexSolver.LpStatus.OPTIMAL) {
                    pseudoCosts.record(j, true, fUp, degUp);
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
                double score = pseudoCosts.score(j, fDown, Math.abs(model.obj[j]));
                if (score > bestScore) {
                    bestScore = score;
                    bestVar = j;
                    bestDownObj = nodeObj + pseudoCosts.estimateDegradation(j, false, fDown);
                    bestUpObj = nodeObj + pseudoCosts.estimateDegradation(j, true, fUp);
                }
            }
        }

        double v = xLp[bestVar];
        double fl = Math.floor(v);
        double cl = Math.ceil(v);
        boolean preferUp = bestDownObj > bestUpObj;
        return BranchDecision.branchInt(bestVar, v, fl, cl, bestDownObj, bestUpObj, preferUp);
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
