package org.ssclab.pl.milp2;

/**
 * Represents a linear cutting plane: sum_k vals[k] * x[cols[k]] <= rhs.
 */
public final class Cut {

    public enum CutType {
        GMI,
        MIR,
        COVER,
        CLIQUE,
        FLOW_COVER
    }

    public final int[] cols;
    public final double[] vals;
    public final double rhs;
    public final CutType type;
    public final double norm;
    public final double efficacy;

    public Cut(int[] cols, double[] vals, double rhs, CutType type, double norm, double efficacy) {
        this.cols = cols;
        this.vals = vals;
        this.rhs = rhs;
        this.type = type;
        this.norm = norm;
        this.efficacy = efficacy;
    }
}
