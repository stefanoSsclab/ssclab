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

    public synchronized boolean isReliable(int varIdx, int reliabilityThreshold) {
        return downCount[varIdx] >= reliabilityThreshold && upCount[varIdx] >= reliabilityThreshold;
    }

    public synchronized double score(int varIdx, double fracDown, double absCj) {
        return scoreUnlocked(varIdx, fracDown, absCj);
    }

    /**
     * Computes a consistent snapshot of pseudo-cost scores for all candidate variables
     * under a single lock acquisition, preventing concurrent mutation during sorting
     * and eliminating O(K log K) lock contention across worker threads.
     */
    public synchronized void fillScores(java.util.List<Integer> vars, double[] xLp, double[] obj, double[] outScores) {
        for (int i = 0; i < vars.size(); i++) {
            int j = vars.get(i);
            double v = xLp[j];
            double s = scoreUnlocked(j, v - Math.floor(v), Math.abs(obj[j]));
            outScores[j] = Double.isNaN(s) ? 0.0 : s;
        }
    }

    private double scoreUnlocked(int varIdx, double fracDown, double absCj) {
        double fracUp = 1.0 - fracDown;
        double avgD = (downCount[varIdx] > 0)
                ? (downSum[varIdx] / downCount[varIdx])
                : (globalDownCount > 0 ? globalDownSum / globalDownCount : Math.max(1e-3, absCj));
        double avgU = (upCount[varIdx] > 0)
                ? (upSum[varIdx] / upCount[varIdx])
                : (globalUpCount > 0 ? globalUpSum / globalUpCount : Math.max(1e-3, absCj));

        double estD = avgD * fracDown;
        double estU = avgU * fracUp;
        return Math.max(estD, 1e-6) * Math.max(estU, 1e-6);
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
