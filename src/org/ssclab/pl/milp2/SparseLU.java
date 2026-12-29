package org.ssclab.pl.milp2;

import java.util.Arrays;

/**
 * Sparse LU factorization with singleton triangularization, Markowitz ordering,
 * threshold partial pivoting, and Product Form of the Inverse (PFI) eta updates.
 */
public final class SparseLU {

    private static final double PIVOT_TOL = 1e-12;
    private static final double MARKOWITZ_TAU = 0.1;
    private static final double FALLBACK_TAU = 1e-4;
    private static final double DROP_TOL = 1e-14;

    private int m;

    // Permutations: rowPerm[step] = origRow, colPerm[step] = origCol (position in basis)
    private int[] rowPerm;
    private int[] colPerm;
    private int[] rowPos; // inverse of rowPerm
    private int[] colPos; // inverse of colPerm

    // L factors by step k: entries (pos > k, multiplier)
    private int[][] lRowPos;
    private double[][] lVal;
    private int[] lLen;

    // U factors by step k: diagonal uDiag[k] and entries (pos > k, value)
    private double[] uDiag;
    private int[][] uColPos;
    private double[][] uVal;
    private int[] uLen;

    private int baseNnz;

    // Eta updates (PFI): B' = B * E_0 * E_1 * ... * E_{etaCount-1}
    private int maxEtas = 80;
    private int etaCount;
    private int etaTotalNnz;
    private long refactorCount;
    private int[] etaPivotRow = new int[80];
    private double[] etaPivotVal = new double[80];
    private int[][] etaIdx = new int[80][];
    private double[][] etaVal = new double[80][];

    private boolean singular;
    private int[] singularPositions;
    private int singularCount;

    // Scratch arrays reused during factorization and solves
    private double[] denseWork = new double[0];
    private int[] nzList = new int[0];
    private boolean[] inNz = new boolean[0];

    public boolean isSingular() {
        return singular;
    }

    public int[] getSingularPositions() {
        return Arrays.copyOf(singularPositions, singularCount);
    }

    public int getEtaCount() {
        return etaCount;
    }

    public long getRefactorCount() {
        return refactorCount;
    }

    /**
     * Rolls back appended PFI eta updates back to targetEtaCount in O(etaCount - targetEtaCount)
     * when no refactorization occurred (e.g. after a strong-branching probe).
     */
    public void truncateEtas(int targetEtaCount) {
        if (targetEtaCount < 0 || targetEtaCount >= etaCount) {
            return;
        }
        for (int e = targetEtaCount; e < etaCount; e++) {
            if (etaIdx[e] != null) {
                etaTotalNnz -= etaIdx[e].length;
                etaIdx[e] = null;
                etaVal[e] = null;
            }
        }
        if (etaTotalNnz < 0) {
            etaTotalNnz = 0;
        }
        etaCount = targetEtaCount;
    }

    public int getRefactorFrequency() {
        return Math.min(80, Math.max(35, m / 3));
    }

    public boolean needsRefactor() {
        if (etaCount >= getRefactorFrequency()) {
            return true;
        }
        if (etaCount >= 16 && etaTotalNnz > 2 * Math.max(m, baseNnz)) {
            return true;
        }
        return false;
    }

    private void ensureWorkCapacity(int dim) {
        if (denseWork.length < dim) {
            denseWork = new double[dim];
            nzList = new int[dim];
            inNz = new boolean[dim];
        }
    }

    /**
     * Factorizes the m x m basis matrix formed by basis[0..m-1] columns of mat.
     */
    public boolean factorize(SparseMatrix mat, int[] basis, int dim) {
        this.m = dim;
        this.refactorCount++;
        this.etaCount = 0;
        this.etaTotalNnz = 0;
        this.singular = false;
        this.singularCount = 0;
        this.baseNnz = 0;
        ensureWorkCapacity(dim);

        if (rowPerm == null || rowPerm.length < dim) {
            rowPerm = new int[dim];
            colPerm = new int[dim];
            rowPos = new int[dim];
            colPos = new int[dim];
            lRowPos = new int[dim][];
            lVal = new double[dim][];
            lLen = new int[dim];
            uDiag = new double[dim];
            uColPos = new int[dim][];
            uVal = new double[dim][];
            uLen = new int[dim];
            singularPositions = new int[dim];
        }

        int baseN = mat.baseN;

        // Build active row lists and column counts
        int[] rowCap = new int[dim];
        int[][] actRowCols = new int[dim][];
        double[][] actRowVals = new double[dim][];
        int[] actRowLen = new int[dim];

        int[] colCap = new int[dim];
        int[][] actColRows = new int[dim][];
        int[] actColLen = new int[dim];

        // First count nonzeros per row and col
        for (int j = 0; j < dim; j++) {
            int colIdx = basis[j];
            if (colIdx < baseN) {
                int len = mat.getColLen(colIdx);
                colCap[j] = Math.max(4, len);
                int[] cRows = mat.getColRows(colIdx);
                for (int t = 0; t < len; t++) {
                    int r = cRows[t];
                    if (r < dim) {
                        rowCap[r]++;
                    }
                }
            } else {
                int r = colIdx - baseN;
                colCap[j] = 4;
                if (r >= 0 && r < dim) {
                    rowCap[r]++;
                }
            }
        }

        for (int i = 0; i < dim; i++) {
            int rc = Math.max(4, rowCap[i] + 2);
            actRowCols[i] = new int[rc];
            actRowVals[i] = new double[rc];
            actColRows[i] = new int[Math.max(4, colCap[i] + 2)];
        }

        for (int j = 0; j < dim; j++) {
            int colIdx = basis[j];
            if (colIdx < baseN) {
                int len = mat.getColLen(colIdx);
                int[] cRows = mat.getColRows(colIdx);
                double[] cVals = mat.getColVals(colIdx);
                for (int t = 0; t < len; t++) {
                    int r = cRows[t];
                    double v = cVals[t];
                    if (r < dim && Math.abs(v) > DROP_TOL) {
                        int rp = actRowLen[r];
                        if (rp >= actRowCols[r].length) {
                            actRowCols[r] = Arrays.copyOf(actRowCols[r], actRowCols[r].length * 2);
                            actRowVals[r] = Arrays.copyOf(actRowVals[r], actRowVals[r].length * 2);
                        }
                        actRowCols[r][rp] = j;
                        actRowVals[r][rp] = v;
                        actRowLen[r] = rp + 1;

                        int cp = actColLen[j];
                        if (cp >= actColRows[j].length) {
                            actColRows[j] = Arrays.copyOf(actColRows[j], actColRows[j].length * 2);
                        }
                        actColRows[j][cp] = r;
                        actColLen[j] = cp + 1;
                    }
                }
            } else {
                int r = colIdx - baseN;
                if (r >= 0 && r < dim) {
                    int rp = actRowLen[r];
                    if (rp >= actRowCols[r].length) {
                        actRowCols[r] = Arrays.copyOf(actRowCols[r], actRowCols[r].length * 2);
                        actRowVals[r] = Arrays.copyOf(actRowVals[r], actRowVals[r].length * 2);
                    }
                    actRowCols[r][rp] = j;
                    actRowVals[r][rp] = -1.0;
                    actRowLen[r] = rp + 1;

                    int cp = actColLen[j];
                    if (cp >= actColRows[j].length) {
                        actColRows[j] = Arrays.copyOf(actColRows[j], actColRows[j].length * 2);
                    }
                    actColRows[j][cp] = r;
                    actColLen[j] = cp + 1;
                }
            }
        }

        boolean[] rowDone = new boolean[dim];
        boolean[] colDone = new boolean[dim];
        Arrays.fill(rowPos, 0, dim, -1);
        Arrays.fill(colPos, 0, dim, -1);

        // Singleton queue for cols and rows
        int[] singQueue = new int[dim * 2];
        int sqHead = 0;
        int sqTail = 0;
        for (int i = 0; i < dim; i++) {
            if (actColLen[i] == 1) {
                singQueue[sqTail++] = i; // positive => col singleton
            }
            if (actRowLen[i] == 1) {
                singQueue[sqTail++] = -(i + 1); // negative => row singleton
            }
        }

        int step = 0;
        while (step < dim) {
            int pivRow = -1;
            int pivCol = -1;
            double pivVal = 0.0;
            boolean isSingleton = false;

            // Phase A: Singleton peeling
            while (sqHead < sqTail) {
                int code = singQueue[sqHead++];
                if (code >= 0) {
                    int j = code;
                    if (colDone[j] || actColLen[j] != 1) {
                        continue;
                    }
                    int r = actColRows[j][0];
                    if (rowDone[r]) {
                        continue;
                    }
                    double v = findValInRow(actRowCols[r], actRowVals[r], actRowLen[r], j);
                    if (Math.abs(v) >= PIVOT_TOL) {
                        pivRow = r;
                        pivCol = j;
                        pivVal = v;
                        isSingleton = true;
                        break;
                    }
                } else {
                    int r = -(code + 1);
                    if (rowDone[r] || actRowLen[r] != 1) {
                        continue;
                    }
                    int j = actRowCols[r][0];
                    double v = actRowVals[r][0];
                    if (!colDone[j] && Math.abs(v) >= PIVOT_TOL) {
                        pivRow = r;
                        pivCol = j;
                        pivVal = v;
                        isSingleton = true;
                        break;
                    }
                }
            }

            // Phase B: Markowitz selection on remaining active submatrix
            if (!isSingleton) {
                long bestMarkowitz = Long.MAX_VALUE;
                double bestScoreVal = 0.0;

                // Try standard threshold first, then fallback threshold if no candidate
                for (int pass = 0; pass < 2 && pivRow < 0; pass++) {
                    double tau = (pass == 0) ? MARKOWITZ_TAU : FALLBACK_TAU;
                    for (int j = 0; j < dim; j++) {
                        if (colDone[j] || actColLen[j] == 0) {
                            continue;
                        }
                        // Find max magnitude in column j
                        double cMax = 0.0;
                        int[] cRows = actColRows[j];
                        int cLen = actColLen[j];
                        for (int t = 0; t < cLen; t++) {
                            int r = cRows[t];
                            double v = Math.abs(findValInRow(actRowCols[r], actRowVals[r], actRowLen[r], j));
                            if (v > cMax) {
                                cMax = v;
                            }
                        }
                        if (cMax < PIVOT_TOL) {
                            continue;
                        }
                        double thresh = Math.max(PIVOT_TOL, tau * cMax);
                        long cDeg = cLen - 1L;
                        for (int t = 0; t < cLen; t++) {
                            int r = cRows[t];
                            double v = findValInRow(actRowCols[r], actRowVals[r], actRowLen[r], j);
                            double av = Math.abs(v);
                            if (av >= thresh) {
                                long mk = cDeg * (actRowLen[r] - 1L);
                                if (mk < bestMarkowitz || (mk == bestMarkowitz && av > bestScoreVal)) {
                                    bestMarkowitz = mk;
                                    bestScoreVal = av;
                                    pivRow = r;
                                    pivCol = j;
                                    pivVal = v;
                                }
                            }
                        }
                        if (bestMarkowitz == 0L) {
                            break;
                        }
                    }
                }
            }

            if (pivRow < 0) {
                // Remaining rows/cols are singular
                this.singular = true;
                for (int j = 0; j < dim; j++) {
                    if (!colDone[j]) {
                        singularPositions[singularCount++] = j;
                    }
                }
                // Fill dummy permutations so arrays stay valid
                int remStep = step;
                for (int i = 0; i < dim; i++) {
                    if (!rowDone[i]) {
                        rowPerm[remStep] = i;
                        rowPos[i] = remStep;
                        remStep++;
                    }
                }
                remStep = step;
                for (int j = 0; j < dim; j++) {
                    if (!colDone[j]) {
                        colPerm[remStep] = j;
                        colPos[j] = remStep;
                        uDiag[remStep] = 1.0;
                        lLen[remStep] = 0;
                        uLen[remStep] = 0;
                        remStep++;
                    }
                }
                return false;
            }

            // Record pivot
            rowPerm[step] = pivRow;
            colPerm[step] = pivCol;
            rowPos[pivRow] = step;
            colPos[pivCol] = step;
            rowDone[pivRow] = true;
            colDone[pivCol] = true;
            uDiag[step] = pivVal;

            // Extract pivot row (excluding pivCol) into U[step] and remove pivRow from its columns' actColRows
            int pRowLen = actRowLen[pivRow];
            int[] pCols = actRowCols[pivRow];
            double[] pVals = actRowVals[pivRow];

            int uCount = 0;
            int[] uTmpCols = new int[pRowLen];
            double[] uTmpVals = new double[pRowLen];

            for (int k = 0; k < pRowLen; k++) {
                int c = pCols[k];
                double v = pVals[k];
                if (c != pivCol && Math.abs(v) > DROP_TOL) {
                    uTmpCols[uCount] = c;
                    uTmpVals[uCount] = v;
                    uCount++;
                }
                if (c != pivCol) {
                    removeRowFromCol(actColRows[c], actColLen, c, pivRow);
                    if (!colDone[c] && actColLen[c] == 1 && sqTail < singQueue.length) {
                        singQueue[sqTail++] = c;
                    }
                }
            }
            uLen[step] = uCount;
            uColPos[step] = (uCount > 0) ? Arrays.copyOf(uTmpCols, uCount) : null;
            uVal[step] = (uCount > 0) ? Arrays.copyOf(uTmpVals, uCount) : null;
            baseNnz += 1 + uCount;

            // Eliminate pivCol from all remaining rows in actColRows[pivCol]
            int cLen = actColLen[pivCol];
            int[] cRows = actColRows[pivCol];
            int lCount = 0;
            int[] lTmpRows = new int[cLen];
            double[] lTmpVals = new double[cLen];

            for (int t = 0; t < cLen; t++) {
                int r = cRows[t];
                if (r == pivRow || rowDone[r]) {
                    continue;
                }
                // Find a_{r, pivCol} and remove pivCol from row r
                double aRP = removeColFromRow(actRowCols[r], actRowVals[r], actRowLen, r, pivCol);
                double mult = aRP / pivVal;
                if (Math.abs(mult) <= DROP_TOL) {
                    if (actRowLen[r] == 1 && sqTail < singQueue.length) {
                        singQueue[sqTail++] = -(r + 1);
                    }
                    continue;
                }
                lTmpRows[lCount] = r;
                lTmpVals[lCount] = mult;
                lCount++;

                if (uCount > 0) {
                    // Sparse row update: row_r -= mult * uRow
                    int rLen = actRowLen[r];
                    int[] rCols = actRowCols[r];
                    double[] rVals = actRowVals[r];
                    int nzCnt = 0;
                    for (int k = 0; k < rLen; k++) {
                        int c = rCols[k];
                        denseWork[c] = rVals[k];
                        nzList[nzCnt++] = c;
                        inNz[c] = true;
                    }
                    for (int k = 0; k < uCount; k++) {
                        int c = uTmpCols[k];
                        double upd = -mult * uTmpVals[k];
                        if (!inNz[c]) {
                            denseWork[c] = upd;
                            nzList[nzCnt++] = c;
                            inNz[c] = true;
                            // Add r to column c's active row list
                            int cp = actColLen[c];
                            if (cp >= actColRows[c].length) {
                                actColRows[c] = Arrays.copyOf(actColRows[c], actColRows[c].length * 2);
                            }
                            actColRows[c][cp] = r;
                            actColLen[c] = cp + 1;
                        } else {
                            denseWork[c] += upd;
                        }
                    }

                    // Write back filtered nonzeros
                    if (nzCnt > actRowCols[r].length) {
                        int newCap = Math.max(nzCnt + 4, actRowCols[r].length * 2);
                        actRowCols[r] = new int[newCap];
                        actRowVals[r] = new double[newCap];
                    }
                    int newLen = 0;
                    for (int k = 0; k < nzCnt; k++) {
                        int c = nzList[k];
                        double v = denseWork[c];
                        denseWork[c] = 0.0;
                        inNz[c] = false;
                        if (Math.abs(v) > DROP_TOL) {
                            actRowCols[r][newLen] = c;
                            actRowVals[r][newLen] = v;
                            newLen++;
                        } else {
                            removeRowFromCol(actColRows[c], actColLen, c, r);
                            if (!colDone[c] && actColLen[c] == 1 && sqTail < singQueue.length) {
                                singQueue[sqTail++] = c;
                            }
                        }
                    }
                    actRowLen[r] = newLen;
                }
                if (actRowLen[r] == 1 && sqTail < singQueue.length) {
                    singQueue[sqTail++] = -(r + 1);
                }
            }

            lLen[step] = lCount;
            lRowPos[step] = (lCount > 0) ? Arrays.copyOf(lTmpRows, lCount) : null;
            lVal[step] = (lCount > 0) ? Arrays.copyOf(lTmpVals, lCount) : null;
            baseNnz += lCount;

            actRowCols[pivRow] = null;
            actRowVals[pivRow] = null;
            actColRows[pivCol] = null;
            step++;
        }

        // Map L's original row indices -> step positions, and U's original col indices -> step positions
        for (int k = 0; k < dim; k++) {
            int ll = lLen[k];
            if (ll > 0) {
                int[] lr = lRowPos[k];
                for (int t = 0; t < ll; t++) {
                    lr[t] = rowPos[lr[t]];
                }
            }
            int ul = uLen[k];
            if (ul > 0) {
                int[] uc = uColPos[k];
                for (int t = 0; t < ul; t++) {
                    uc[t] = colPos[uc[t]];
                }
            }
        }
        return true;
    }

    private static double findValInRow(int[] cols, double[] vals, int len, int targetCol) {
        for (int k = 0; k < len; k++) {
            if (cols[k] == targetCol) {
                return vals[k];
            }
        }
        return 0.0;
    }

    private static double removeColFromRow(int[] cols, double[] vals, int[] rowLen, int r, int targetCol) {
        int len = rowLen[r];
        for (int k = 0; k < len; k++) {
            if (cols[k] == targetCol) {
                double v = vals[k];
                int last = len - 1;
                cols[k] = cols[last];
                vals[k] = vals[last];
                rowLen[r] = last;
                return v;
            }
        }
        return 0.0;
    }

    private static void removeRowFromCol(int[] rows, int[] colLen, int c, int targetRow) {
        int len = colLen[c];
        for (int k = 0; k < len; k++) {
            if (rows[k] == targetRow) {
                rows[k] = rows[len - 1];
                colLen[c] = len - 1;
                return;
            }
        }
    }

    /**
     * Records a PFI eta vector corresponding to replacing basis column pivotRow with a_q,
     * where d = B^{-1} a_q was already computed via current LU+etas.
     */
    public void update(int pivotRow, double[] d, double pivotVal) {
        if (etaCount >= maxEtas) {
            int newMax = maxEtas * 2;
            etaPivotRow = Arrays.copyOf(etaPivotRow, newMax);
            etaPivotVal = Arrays.copyOf(etaPivotVal, newMax);
            etaIdx = Arrays.copyOf(etaIdx, newMax);
            etaVal = Arrays.copyOf(etaVal, newMax);
            maxEtas = newMax;
        }
        int cnt = 0;
        for (int i = 0; i < m; i++) {
            if (i != pivotRow && Math.abs(d[i]) > 1e-15) {
                cnt++;
            }
        }
        int[] idx = new int[cnt];
        double[] val = new double[cnt];
        int p = 0;
        for (int i = 0; i < m; i++) {
            if (i != pivotRow && Math.abs(d[i]) > 1e-15) {
                idx[p] = i;
                val[p] = d[i];
                p++;
            }
        }
        etaPivotRow[etaCount] = pivotRow;
        etaPivotVal[etaCount] = pivotVal;
        etaIdx[etaCount] = idx;
        etaVal[etaCount] = val;
        etaCount++;
        etaTotalNnz += cnt + 1;
    }

    /**
     * Solves B x = rhs in-place (overwrites x with the solution).
     */
    public void ftran(double[] x) {
        ensureWorkCapacity(m);

        // 1. Apply P: w[k] = x[rowPerm[k]]
        for (int k = 0; k < m; k++) {
            denseWork[k] = x[rowPerm[k]];
        }

        // 2. Forward solve L z = w
        for (int k = 0; k < m; k++) {
            double zk = denseWork[k];
            if (zk != 0.0) {
                int ll = lLen[k];
                if (ll > 0) {
                    int[] lr = lRowPos[k];
                    double[] lv = lVal[k];
                    for (int t = 0; t < ll; t++) {
                        denseWork[lr[t]] -= lv[t] * zk;
                    }
                }
            }
        }

        // 3. Backward solve U v = z
        for (int k = m - 1; k >= 0; k--) {
            double sum = denseWork[k];
            int ul = uLen[k];
            if (ul > 0) {
                int[] uc = uColPos[k];
                double[] uv = uVal[k];
                for (int t = 0; t < ul; t++) {
                    sum -= uv[t] * denseWork[uc[t]];
                }
            }
            denseWork[k] = sum / uDiag[k];
        }

        // 4. Apply Q: x[colPerm[k]] = denseWork[k]
        for (int k = 0; k < m; k++) {
            x[colPerm[k]] = denseWork[k];
            denseWork[k] = 0.0;
        }

        // 5. Apply PFI eta updates forward
        for (int e = 0; e < etaCount; e++) {
            int pRow = etaPivotRow[e];
            double xp = x[pRow] / etaPivotVal[e];
            x[pRow] = xp;
            if (xp != 0.0) {
                int[] idx = etaIdx[e];
                double[] val = etaVal[e];
                for (int t = 0; t < idx.length; t++) {
                    x[idx[t]] -= val[t] * xp;
                }
            }
        }
    }

    /**
     * Solves B^T y = rhs in-place (overwrites y with the solution).
     */
    public void btran(double[] y) {
        ensureWorkCapacity(m);

        // 1. Apply PFI eta transposes backward
        for (int e = etaCount - 1; e >= 0; e--) {
            int pRow = etaPivotRow[e];
            double sum = y[pRow];
            int[] idx = etaIdx[e];
            double[] val = etaVal[e];
            for (int t = 0; t < idx.length; t++) {
                sum -= val[t] * y[idx[t]];
            }
            y[pRow] = sum / etaPivotVal[e];
        }

        // 2. Apply Q^T: v[k] = y[colPerm[k]]
        for (int k = 0; k < m; k++) {
            denseWork[k] = y[colPerm[k]];
        }

        // 3. Forward solve U^T z = v
        for (int k = 0; k < m; k++) {
            double zk = denseWork[k] / uDiag[k];
            denseWork[k] = zk;
            if (zk != 0.0) {
                int ul = uLen[k];
                if (ul > 0) {
                    int[] uc = uColPos[k];
                    double[] uv = uVal[k];
                    for (int t = 0; t < ul; t++) {
                        denseWork[uc[t]] -= uv[t] * zk;
                    }
                }
            }
        }

        // 4. Backward solve L^T u = z
        for (int k = m - 1; k >= 0; k--) {
            double sum = denseWork[k];
            int ll = lLen[k];
            if (ll > 0) {
                int[] lr = lRowPos[k];
                double[] lv = lVal[k];
                for (int t = 0; t < ll; t++) {
                    sum -= lv[t] * denseWork[lr[t]];
                }
            }
            denseWork[k] = sum;
        }

        // 5. Apply P^T: y[rowPerm[k]] = denseWork[k]
        for (int k = 0; k < m; k++) {
            y[rowPerm[k]] = denseWork[k];
            denseWork[k] = 0.0;
        }
    }
}
