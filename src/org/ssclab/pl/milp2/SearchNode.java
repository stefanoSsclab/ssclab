package org.ssclab.pl.milp2;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Compact node in the Branch-and-Cut search tree.
 * Bounds are stored as a persistent immutable delta chain relative to root treeModel bounds,
 * eliminating O(n) double[] copies per open node and cutting queue RAM by ~20-50x.
 */
public final class SearchNode {

    private static final AtomicLong ID_SEQ = new AtomicLong();

    /**
     * Immutable single-variable monotonic bound tightening relative to parent.
     */
    public static final class BoundDelta {
        public final BoundDelta parent;
        public final int varIdx;
        public final double lb;
        public final double ub;

        public BoundDelta(BoundDelta parent, int varIdx, double lb, double ub) {
            this.parent = parent;
            this.varIdx = varIdx;
            this.lb = lb;
            this.ub = ub;
        }
    }

    public final long id;
    public final BoundDelta bounds;
    public final BasisSnapshot basis;
    public final double parentBound;
    public final double estimate;
    public final int depth;

    public final int branchVar;
    public final boolean branchUp;
    public final double branchFrac;

    public volatile boolean removed;

    public SearchNode(
            BoundDelta bounds,
            BasisSnapshot basis,
            double parentBound,
            double estimate,
            int depth,
            int branchVar,
            boolean branchUp,
            double branchFrac) {
        this.id = ID_SEQ.incrementAndGet();
        this.bounds = bounds;
        this.basis = basis;
        this.parentBound = parentBound;
        this.estimate = estimate;
        this.depth = depth;
        this.branchVar = branchVar;
        this.branchUp = branchUp;
        this.branchFrac = branchFrac;
    }

    /**
     * Materializes this node's full variable bounds into reusable worker buffers
     * starting from the root treeModel bounds. Because bound tightenings down the
     * B&C tree are monotonic, applying deltas from leaf to root via max/min is exact.
     */
    public void materializeBounds(double[] rootLb, double[] rootUb, double[] outLb, double[] outUb) {
        System.arraycopy(rootLb, 0, outLb, 0, rootLb.length);
        System.arraycopy(rootUb, 0, outUb, 0, rootUb.length);
        for (BoundDelta d = bounds; d != null; d = d.parent) {
            int j = d.varIdx;
            if (d.lb > outLb[j]) {
                outLb[j] = d.lb;
            }
            if (d.ub < outUb[j]) {
                outUb[j] = d.ub;
            }
        }
    }
}
