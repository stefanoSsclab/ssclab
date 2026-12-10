package org.ssclab.pl.milp2;

import java.util.Arrays;

/**
 * Dynamic sparse matrix supporting both row (CSR) and column (CSC) views for
 * bounded-variable Revised Dual Simplex:
 *   A x - I s = 0
 * where columns 0..baseN-1 are structural variables and columns baseN..baseN+m-1
 * are logical (slack/surplus) variables (-e_i).
 * Supports appending cutting planes at the bottom and truncating them back.
 */
public final class SparseMatrix {

    public final int baseN;
    public final int baseM;
    private int m;

    // Row storage (0 .. m-1)
    private int[][] rowCols;
    private double[][] rowVals;
    private int rowCapacity;

    // Column storage for structural variables (0 .. baseN-1)
    private final int[][] colRows;
    private final double[][] colVals;
    private final int[] colLen;

    public SparseMatrix(int baseN, int baseM, int[][] initialRowCols, double[][] initialRowVals) {
        this.baseN = baseN;
        this.baseM = baseM;
        this.m = baseM;
        this.rowCapacity = Math.max(baseM + 64, baseM * 2);

        this.rowCols = new int[rowCapacity][];
        this.rowVals = new double[rowCapacity][];
        for (int i = 0; i < baseM; i++) {
            this.rowCols[i] = Arrays.copyOf(initialRowCols[i], initialRowCols[i].length);
            this.rowVals[i] = Arrays.copyOf(initialRowVals[i], initialRowVals[i].length);
        }

        // Build CSC for structural columns
        int[] counts = new int[baseN];
        for (int i = 0; i < baseM; i++) {
            int[] cols = this.rowCols[i];
            for (int k = 0; k < cols.length; k++) {
                counts[cols[k]]++;
            }
        }

        this.colRows = new int[baseN][];
        this.colVals = new double[baseN][];
        this.colLen = new int[baseN];
        for (int j = 0; j < baseN; j++) {
            int cap = Math.max(4, counts[j] + 4);
            this.colRows[j] = new int[cap];
            this.colVals[j] = new double[cap];
        }

        for (int i = 0; i < baseM; i++) {
            int[] cols = this.rowCols[i];
            double[] vals = this.rowVals[i];
            for (int k = 0; k < cols.length; k++) {
                int j = cols[k];
                int pos = colLen[j]++;
                colRows[j][pos] = i;
                colVals[j][pos] = vals[k];
            }
        }
    }

    public int getNumRows() {
        return m;
    }

    public int getNumStructuralCols() {
        return baseN;
    }

    public int getTotalCols() {
        return baseN + m;
    }

    public int[] getRowCols(int row) {
        return rowCols[row];
    }

    public double[] getRowVals(int row) {
        return rowVals[row];
    }

    public int[] getColRows(int col) {
        return colRows[col];
    }

    public double[] getColVals(int col) {
        return colVals[col];
    }

    public int getColLen(int col) {
        return colLen[col];
    }

    /**
     * Appends a new row (cutting plane) and returns its new row index.
     */
    public int appendRow(int[] cols, double[] vals) {
        int newRow = m;
        if (m >= rowCapacity) {
            int newCap = rowCapacity * 2;
            rowCols = Arrays.copyOf(rowCols, newCap);
            rowVals = Arrays.copyOf(rowVals, newCap);
            rowCapacity = newCap;
        }
        rowCols[newRow] = Arrays.copyOf(cols, cols.length);
        rowVals[newRow] = Arrays.copyOf(vals, vals.length);

        for (int k = 0; k < cols.length; k++) {
            int j = cols[k];
            int len = colLen[j];
            if (len >= colRows[j].length) {
                int newCap = Math.max(4, colRows[j].length * 2);
                colRows[j] = Arrays.copyOf(colRows[j], newCap);
                colVals[j] = Arrays.copyOf(colVals[j], newCap);
            }
            colRows[j][len] = newRow;
            colVals[j][len] = vals[k];
            colLen[j] = len + 1;
        }
        m++;
        return newRow;
    }

    /**
     * Truncates appended rows down to targetM (must be >= baseM).
     */
    public void truncateRows(int targetM) {
        if (targetM < baseM || targetM >= m) {
            return;
        }
        for (int i = targetM; i < m; i++) {
            int[] cols = rowCols[i];
            if (cols != null) {
                for (int k = 0; k < cols.length; k++) {
                    int j = cols[k];
                    while (colLen[j] > 0 && colRows[j][colLen[j] - 1] >= targetM) {
                        colLen[j]--;
                    }
                }
            }
            rowCols[i] = null;
            rowVals[i] = null;
        }
        m = targetM;
    }

    /**
     * Extracts column j (structural or logical) into dense vector out[0..m-1].
     */
    public void extractCol(int j, double[] out) {
        Arrays.fill(out, 0, m, 0.0);
        if (j < baseN) {
            int len = colLen[j];
            int[] r = colRows[j];
            double[] v = colVals[j];
            for (int k = 0; k < len; k++) {
                out[r[k]] = v[k];
            }
        } else {
            int row = j - baseN;
            if (row >= 0 && row < m) {
                out[row] = -1.0;
            }
        }
    }

    /**
     * Computes y^T * a_j for column j.
     */
    public double dotCol(int j, double[] y) {
        if (j < baseN) {
            int len = colLen[j];
            int[] r = colRows[j];
            double[] v = colVals[j];
            double sum = 0.0;
            for (int k = 0; k < len; k++) {
                sum += y[r[k]] * v[k];
            }
            return sum;
        } else {
            int row = j - baseN;
            return (row >= 0 && row < m) ? -y[row] : 0.0;
        }
    }

    /**
     * Computes out = sum_{i: rho[i] != 0} rho[i] * A[i, :] over structural columns,
     * and sets out[baseN + i] = -rho[i] for logical columns.
     */
    public void computePivotRow(double[] rho, double[] out, int[] activeRowsScratch) {
        Arrays.fill(out, 0, baseN + m, 0.0);
        for (int i = 0; i < m; i++) {
            double ri = rho[i];
            if (Math.abs(ri) > 1e-15) {
                out[baseN + i] = -ri;
                int[] cols = rowCols[i];
                double[] vals = rowVals[i];
                for (int k = 0; k < cols.length; k++) {
                    out[cols[k]] += ri * vals[k];
                }
            }
        }
    }

    /**
     * Accumulates a * val into dense rhs[0..m-1] for column j.
     */
    public void axpyCol(int j, double alpha, double[] rhs) {
        if (alpha == 0.0) {
            return;
        }
        if (j < baseN) {
            int len = colLen[j];
            int[] r = colRows[j];
            double[] v = colVals[j];
            for (int k = 0; k < len; k++) {
                rhs[r[k]] += alpha * v[k];
            }
        } else {
            int row = j - baseN;
            if (row >= 0 && row < m) {
                rhs[row] -= alpha;
            }
        }
    }
}
