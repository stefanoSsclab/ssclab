package org.ssclab.pl.milp2;

/**
 * Thread-safe pseudo-cost tracker for reliability branching.
 */
public final class PseudoCostTable {

    private final int numVars;
    private final double[] downSum;
    private final double[] upSum;
    private final int[] downCount;
    private final int[] upCount;
    private final int[] sbProbes;

    private double globalDownSum;
    private double globalUpSum;
    private int globalDownCount;
    private int globalUpCount;

    public PseudoCostTable(int numVars) {
        this.numVars = numVars;
        this.downSum = new double[numVars];
        this.upSum = new double[numVars];
        this.downCount = new int[numVars];
        this.upCount = new int[numVars];
        this.sbProbes = new int[numVars];
    }

    public synchronized void record(int varIdx, boolean isUp, double frac, double degradation) {
        if (varIdx < 0 || varIdx >= numVars || frac <= 1e-6) {
            return;
        }
        double deg = Math.max(0.0, degradation);
        double unit = deg / frac;
        if (isUp) {
            upSum[varIdx] += unit;
            upCount[varIdx]++;
            globalUpSum += unit;
            globalUpCount++;
        } else {
            downSum[varIdx] += unit;
            downCount[varIdx]++;
            globalDownSum += unit;
            globalDownCount++;
        }
    }

    public synchronized void recordStrongBranchAttempt(int varIdx) {
        if (varIdx >= 0 && varIdx < numVars) {
            sbProbes[varIdx]++;
        }
    }

    /**
     * Computes a consistent snapshot of pseudo-cost scores, degradation estimates, and reliability
     * flags for all fractional candidates under a single lock acquisition (zero boxing, 1 lock/node).
     * Returns true if at least one candidate is unreliable (needs strong branching).
     */
    public synchronized boolean fillCandidateSnapshot(
            int[] vars, int count,
            double[] xLp, double[] nodeLb, double[] nodeUb, double[] obj,
            int reliabilityThreshold,
            double[] outScores, double[] outDownDeg, double[] outUpDeg, boolean[] outReliable) {
        boolean anyUnreliable = false;
        double gDownAvg = (globalDownCount > 0) ? (globalDownSum / globalDownCount) : -1.0;
        double gUpAvg = (globalUpCount > 0) ? (globalUpSum / globalUpCount) : -1.0;

        final int sbCap = 2 * reliabilityThreshold;
        for (int i = 0; i < count; i++) {
            int j = vars[i];
            double v = xLp[j];
            if (!Double.isInfinite(nodeLb[j]) && v < nodeLb[j]) v = nodeLb[j];
            if (!Double.isInfinite(nodeUb[j]) && v > nodeUb[j]) v = nodeUb[j];
            double fDown = v - Math.floor(v);
            double fUp = 1.0 - fDown;
            double absCj = Math.abs(obj[j]);

            double avgD, avgDEst;
            if (downCount[j] > 0) {
                avgD = downSum[j] / downCount[j];
                avgDEst = avgD;
            } else if (gDownAvg >= 0.0) {
                avgD = gDownAvg;
                avgDEst = gDownAvg;
            } else {
                avgD = Math.max(1e-3, absCj);
                avgDEst = 1e-3;
            }
            double avgU, avgUEst;
            if (upCount[j] > 0) {
                avgU = upSum[j] / upCount[j];
                avgUEst = avgU;
            } else if (gUpAvg >= 0.0) {
                avgU = gUpAvg;
                avgUEst = gUpAvg;
            } else {
                avgU = Math.max(1e-3, absCj);
                avgUEst = 1e-3;
            }

            double estD = avgD * fDown;
            double estU = avgU * fUp;
            double s = Math.max(estD, 1e-6) * Math.max(estU, 1e-6);

            outScores[j] = Double.isNaN(s) ? 0.0 : s;
            outDownDeg[j] = avgDEst * fDown;
            outUpDeg[j] = avgUEst * fUp;
            boolean rel = (downCount[j] >= reliabilityThreshold && upCount[j] >= reliabilityThreshold)
                    || sbProbes[j] >= sbCap;
            outReliable[j] = rel;
            if (!rel) {
                anyUnreliable = true;
            }
        }
        return anyUnreliable;
    }

    public synchronized double estimateDegradation(int varIdx, boolean isUp, double frac) {
        if (isUp) {
            double avg = (upCount[varIdx] > 0)
                    ? (upSum[varIdx] / upCount[varIdx])
                    : (globalUpCount > 0 ? globalUpSum / globalUpCount : 1e-3);
            return avg * frac;
        } else {
            double avg = (downCount[varIdx] > 0)
                    ? (downSum[varIdx] / downCount[varIdx])
                    : (globalDownCount > 0 ? globalDownSum / globalDownCount : 1e-3);
            return avg * frac;
        }
    }
}
