package org.ssclab.pl.milp2;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Node in the Branch-and-Cut search tree.
 */
public final class SearchNode {

    private static final AtomicLong ID_SEQ = new AtomicLong();

    public final long id;
    public final double[] lb;
    public final double[] ub;
    public final BasisSnapshot basis;
    public final double parentBound;
    public final double estimate;
    public final int depth;

    public final int branchVar;
    public final boolean branchUp;
    public final double branchFrac;

    public volatile boolean removed;

    public SearchNode(
            double[] lb,
            double[] ub,
            BasisSnapshot basis,
            double parentBound,
            double estimate,
            int depth,
            int branchVar,
            boolean branchUp,
            double branchFrac) {
        this.id = ID_SEQ.incrementAndGet();
        this.lb = lb;
        this.ub = ub;
        this.basis = basis;
        this.parentBound = parentBound;
        this.estimate = estimate;
        this.depth = depth;
        this.branchVar = branchVar;
        this.branchUp = branchUp;
        this.branchFrac = branchFrac;
    }
}
