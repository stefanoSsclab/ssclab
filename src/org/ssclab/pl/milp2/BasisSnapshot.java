package org.ssclab.pl.milp2;

import java.util.Arrays;

/**
 * Lightweight basis snapshot for warm-starting child nodes in Branch-and-Cut.
 */
public final class BasisSnapshot {

    public static final byte BASIC = 0;
    public static final byte AT_LOWER = 1;
    public static final byte AT_UPPER = 2;
    public static final byte FIXED = 3;
    public static final byte FREE = 4;

    public final int[] basis;
    public final byte[] varStatus;
    public final int numRows;

    public BasisSnapshot(int[] basis, byte[] varStatus, int numRows) {
        this(basis, varStatus, numRows, varStatus.length);
    }

    public BasisSnapshot(int[] basis, byte[] varStatus, int numRows, int totalCols) {
        this.basis = Arrays.copyOf(basis, numRows);
        this.varStatus = Arrays.copyOf(varStatus, Math.min(totalCols, varStatus.length));
        this.numRows = numRows;
    }
}
