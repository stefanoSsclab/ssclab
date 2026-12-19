package org.ssclab.pl.milp2;

import java.util.Arrays;
import java.util.List;

/**
 * Bounded-variable Revised Dual Simplex solver with:
 * - Sparse LU factorization + PFI eta updates
 * - Dual Steepest Edge (DSE) pricing
 * - Harris two-pass ratio test + Bound-Flipping Ratio Test (BFRT)
 * - Maros bounded Dual Phase 1 for unbounded/free dual infeasibility
 * - Cost perturbation anti-degeneracy with exact unperturbed cleanup
 * - Warm-start from BasisSnapshot (including hot-LU skip during plunging)
 * - Dynamic cut addition and Strong Branching probing
 */
public final class DualSimplexSolver {

    public enum LpStatus {
        OPTIMAL,
        INFEASIBLE,
        UNBOUNDED,
        ITERATION_LIMIT,
        NUMERICAL_ERROR
    }

    public static final class LpResult {
        public final LpStatus status;
        public final double objVal; // in model's internal minimization sense (+ objOffset)
        public final double[] primalValues; // length n (structural only)
        public final BasisSnapshot basis;
        public final int iterations;
        public final double[] dualValues; // length model.numRows (internal min sense), null if non-optimal
        public final double[] reducedCosts; // length n (internal min sense), null if non-optimal

        public LpResult(LpStatus status, double objVal, double[] primalValues, BasisSnapshot basis, int iterations) {
            this(status, objVal, primalValues, basis, iterations, null, null);
        }

        public LpResult(LpStatus status, double objVal, double[] primalValues, BasisSnapshot basis, int iterations,
                double[] dualValues, double[] reducedCosts) {
            this.status = status;
            this.objVal = objVal;
            this.primalValues = primalValues;
            this.basis = basis;
            this.iterations = iterations;
            this.dualValues = dualValues;
            this.reducedCosts = reducedCosts;
        }
    }

    private final MipModel model;
    private final SolverConfig config;
    private final SparseMatrix matrix;
    private final SparseLU lu;

    private final int n; // structural vars
    private final int baseM; // original rows (at least 1)
    private int m; // current rows (baseM + cuts)
    private int totalCols; // n + m

    private double[] cost; // length totalCols (with cuts)
    private double[] origCost; // unperturbed cost
    private double[] lb; // current working bounds (length totalCols)
    private double[] ub;
    private double[] savedNodeLb; // structural node bounds (length n)
    private double[] savedNodeUb;

    private int[] basis; // length m: basic col index for row pos i
    private byte[] varStatus; // length totalCols
    private double[] xB; // length m: basic variable values
    private double[] pi; // length m: dual multipliers
    private double[] dj; // length totalCols: reduced costs c - pi^T A
    private double[] dseWeight; // length m: ||e_i^T B^-1||_2^2

    private boolean hasHotLU;
    private boolean perturbed;

    // Reusable work arrays
    private double[] rhoWork;
    private double[] ftranWork;
    private double[] tauWork;
    private double[] rhsWork;
    private double[] alphaWork;
    private double[] flipRhsWork;

    private int[] candCol;
    private double[] candRatio;
    private double[] candAbsAlpha;
    private int[] candOrder;
    private int[] tmpSortOrder;

    // Strong branching saved state buffers
    private int[] sbSavedBasis;
    private byte[] sbSavedStatus;
    private double[] sbSavedDse;
    private double[] sbSavedPi;
    private double[] sbSavedDj;
    private double[] sbSavedXb;
    private double[] sbSavedLb;
    private double[] sbSavedUb;

    public DualSimplexSolver(MipModel model, SolverConfig config) {
        this.model = model;
        this.config = config;
        this.n = model.numVars;
        this.baseM = Math.max(1, model.numRows);
        this.m = this.baseM;
        this.totalCols = this.n + this.m;

        this.matrix = model.toSparseMatrix();
        this.lu = new SparseLU();

        allocateCapacity(this.m + 64);

        // Initialize structural costs and bounds
        for (int j = 0; j < n; j++) {
            origCost[j] = model.obj[j];
            cost[j] = model.obj[j];
            lb[j] = model.lb[j];
            ub[j] = model.ub[j];
        }
        // Logical columns (n .. n + baseM - 1)
        if (model.numRows == 0) {
            origCost[n] = 0.0;
            cost[n] = 0.0;
            lb[n] = 0.0;
            ub[n] = 0.0;
        } else {
            for (int i = 0; i < baseM; i++) {
                origCost[n + i] = 0.0;
                cost[n + i] = 0.0;
                lb[n + i] = model.rowLhs[i];
                ub[n + i] = model.rowRhs[i];
            }
        }
        savedNodeLb = Arrays.copyOf(lb, n);
        savedNodeUb = Arrays.copyOf(ub, n);

        initAllLogicalBasis();
    }

    private void allocateCapacity(int rowCap) {
        int colCap = n + rowCap;
        if (cost != null && basis.length >= rowCap) {
            return;
        }
        int newRowCap = Math.max(rowCap, (basis == null ? 64 : basis.length * 2));
        int newColCap = n + newRowCap;

        cost = (cost == null) ? new double[newColCap] : Arrays.copyOf(cost, newColCap);
        origCost = (origCost == null) ? new double[newColCap] : Arrays.copyOf(origCost, newColCap);
        lb = (lb == null) ? new double[newColCap] : Arrays.copyOf(lb, newColCap);
        ub = (ub == null) ? new double[newColCap] : Arrays.copyOf(ub, newColCap);

        basis = (basis == null) ? new int[newRowCap] : Arrays.copyOf(basis, newRowCap);
        varStatus = (varStatus == null) ? new byte[newColCap] : Arrays.copyOf(varStatus, newColCap);
        xB = (xB == null) ? new double[newRowCap] : Arrays.copyOf(xB, newRowCap);
        pi = (pi == null) ? new double[newRowCap] : Arrays.copyOf(pi, newRowCap);
        dj = (dj == null) ? new double[newColCap] : Arrays.copyOf(dj, newColCap);
        dseWeight = (dseWeight == null) ? new double[newRowCap] : Arrays.copyOf(dseWeight, newRowCap);

        rhoWork = new double[newRowCap];
        ftranWork = new double[newRowCap];
        tauWork = new double[newRowCap];
        rhsWork = new double[newRowCap];
        flipRhsWork = new double[newRowCap];
        alphaWork = new double[newColCap];

        candCol = new int[newColCap];
        candRatio = new double[newColCap];
        candAbsAlpha = new double[newColCap];
        candOrder = new int[newColCap];
        tmpSortOrder = new int[newColCap];
    }

    public int getNumRows() {
        return m;
    }

    public int getBaseNumRows() {
        return baseM;
    }

    public int getNumStructuralVars() {
        return n;
    }

    public int getBasicVar(int rowPos) {
        return basis[rowPos];
    }

    public double getBasicValue(int rowPos) {
        return xB[rowPos];
    }

    public byte getVarStatus(int col) {
        return varStatus[col];
    }

    public double getReducedCost(int col) {
        return dj[col];
    }

    public double getColLb(int col) {
        return lb[col];
    }

    public double getColUb(int col) {
        return ub[col];
    }

    public double getDualValue(int row) {
        return pi[row];
    }

    public SparseMatrix getMatrix() {
        return matrix;
    }

    public BasisSnapshot captureBasis() {
        return new BasisSnapshot(basis, varStatus, m);
    }

    public void initAllLogicalBasis() {
        for (int j = 0; j < n; j++) {
            varStatus[j] = chooseInitialNonbasicStatus(j, origCost[j]);
        }
        for (int i = 0; i < m; i++) {
            basis[i] = n + i;
            varStatus[n + i] = BasisSnapshot.BASIC;
            dseWeight[i] = 1.0;
        }
        hasHotLU = false;
    }

    private byte chooseInitialNonbasicStatus(int j, double rc) {
        double lo = lb[j];
        double hi = ub[j];
        if (!Double.isInfinite(lo) && !Double.isInfinite(hi)) {
            if (Math.abs(hi - lo) <= config.zeroTol) {
                return BasisSnapshot.FIXED;
            }
            return (rc >= -config.dualTol) ? BasisSnapshot.AT_LOWER : BasisSnapshot.AT_UPPER;
        }
        if (!Double.isInfinite(lo)) {
            return BasisSnapshot.AT_LOWER;
        }
        if (!Double.isInfinite(hi)) {
            return BasisSnapshot.AT_UPPER;
        }
        return BasisSnapshot.FREE;
    }

    /**
     * Solves from scratch using the current structural bounds of the model.
     */
    public LpResult solveInitial(int maxIter) {
        System.arraycopy(model.lb, 0, lb, 0, n);
        System.arraycopy(model.ub, 0, ub, 0, n);
        System.arraycopy(lb, 0, savedNodeLb, 0, n);
        System.arraycopy(ub, 0, savedNodeUb, 0, n);
        for (int j = 0; j < n; j++) {
            if (lb[j] > ub[j] + config.primalTol) {
                return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, 0);
            }
        }
        initAllLogicalBasis();
        return solveInternal(maxIter, true);
    }

    /**
     * Finds any primal-feasible solution using zero objective (c = 0), which is
     * immediately dual-feasible, terminating as soon as primal feasibility is reached
     * (or proving infeasibility). Evaluates the true objective at the returned point.
     */
    public LpResult solveFeasibleOnly(int maxIter) {
        System.arraycopy(model.lb, 0, lb, 0, n);
        System.arraycopy(model.ub, 0, ub, 0, n);
        System.arraycopy(lb, 0, savedNodeLb, 0, n);
        System.arraycopy(ub, 0, savedNodeUb, 0, n);
        for (int j = 0; j < n; j++) {
            if (lb[j] > ub[j] + config.primalTol) {
                return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, 0);
            }
        }
        Arrays.fill(origCost, 0, totalCols, 0.0);
        Arrays.fill(cost, 0, totalCols, 0.0);
        initAllLogicalBasis();
        LpResult res = solveInternal(maxIter, true);

        System.arraycopy(model.obj, 0, origCost, 0, n);
        Arrays.fill(origCost, n, totalCols, 0.0);
        System.arraycopy(origCost, 0, cost, 0, totalCols);

        if (res.status == LpStatus.OPTIMAL && res.primalValues != null) {
            double trueObj = model.objOffset;
            for (int j = 0; j < n; j++) {
                trueObj += model.obj[j] * res.primalValues[j];
            }
            return new LpResult(LpStatus.OPTIMAL, trueObj, res.primalValues, res.basis, res.iterations);
        }
        return res;
    }

    /**
     * Warm-start solve with new structural bounds [nodeLb, nodeUb].
     * If reuseHotLU is true and basis matches current hot LU, skips refactorization.
     */
    public LpResult warmStartSolve(BasisSnapshot snap, double[] nodeLb, double[] nodeUb, int maxIter, boolean reuseHotLU) {
        if (snap != null && snap.numRows != m) {
            // Cut mismatch -> truncate extra cuts if snap has fewer rows (or re-init if snap has more)
            if (snap.numRows >= baseM && snap.numRows < m) {
                truncateCuts(snap.numRows);
            } else {
                snap = null;
            }
        }

        System.arraycopy(nodeLb, 0, lb, 0, n);
        System.arraycopy(nodeUb, 0, ub, 0, n);
        System.arraycopy(nodeLb, 0, savedNodeLb, 0, n);
        System.arraycopy(nodeUb, 0, savedNodeUb, 0, n);

        // Quick bound consistency check
        for (int j = 0; j < n; j++) {
            if (lb[j] > ub[j] + config.primalTol) {
                return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, 0);
            }
        }

        boolean sameBasis = false;
        if (snap != null) {
            sameBasis = hasHotLU && !lu.needsRefactor();
            if (sameBasis) {
                for (int i = 0; i < m; i++) {
                    if (basis[i] != snap.basis[i]) {
                        sameBasis = false;
                        break;
                    }
                }
            }
            System.arraycopy(snap.basis, 0, basis, 0, m);
            System.arraycopy(snap.varStatus, 0, varStatus, 0, totalCols);
            for (int j = 0; j < totalCols; j++) {
                if (varStatus[j] != BasisSnapshot.BASIC) {
                    if (!Double.isInfinite(lb[j]) && !Double.isInfinite(ub[j]) && Math.abs(ub[j] - lb[j]) <= config.zeroTol) {
                        varStatus[j] = BasisSnapshot.FIXED;
                    } else if (varStatus[j] == BasisSnapshot.FIXED && Math.abs(ub[j] - lb[j]) > config.zeroTol) {
                        varStatus[j] = !Double.isInfinite(lb[j]) ? BasisSnapshot.AT_LOWER
                                : (!Double.isInfinite(ub[j]) ? BasisSnapshot.AT_UPPER : BasisSnapshot.FREE);
                    } else if (varStatus[j] == BasisSnapshot.AT_LOWER && Double.isInfinite(lb[j])) {
                        varStatus[j] = !Double.isInfinite(ub[j]) ? BasisSnapshot.AT_UPPER : BasisSnapshot.FREE;
                    } else if (varStatus[j] == BasisSnapshot.AT_UPPER && Double.isInfinite(ub[j])) {
                        varStatus[j] = !Double.isInfinite(lb[j]) ? BasisSnapshot.AT_LOWER : BasisSnapshot.FREE;
                    }
                }
            }
        } else {
            initAllLogicalBasis();
        }

        return solveInternal(maxIter, !(reuseHotLU && sameBasis));
    }

    /**
     * Appends cutting planes and re-optimizes starting from the current optimal basis.
     */
    public LpResult addCutsAndReoptimize(List<Cut> cuts, int maxIter) {
        if (cuts == null || cuts.isEmpty()) {
            return solveInternal(maxIter, !hasHotLU);
        }
        int newM = m + cuts.size();
        allocateCapacity(newM + 32);

        for (int k = 0; k < cuts.size(); k++) {
            Cut cut = cuts.get(k);
            int rowIdx = matrix.appendRow(cut.cols, cut.vals);
            int logicalCol = n + rowIdx;
            origCost[logicalCol] = 0.0;
            cost[logicalCol] = 0.0;
            lb[logicalCol] = Double.NEGATIVE_INFINITY;
            ub[logicalCol] = cut.rhs;

            basis[rowIdx] = logicalCol;
            varStatus[logicalCol] = BasisSnapshot.BASIC;
            pi[rowIdx] = 0.0;
            dseWeight[rowIdx] = 1.0;

            // Initial basic value x_s = a_cut^T x
            double act = 0.0;
            for (int t = 0; t < cut.cols.length; t++) {
                act += cut.vals[t] * getCurrentVarValue(cut.cols[t]);
            }
            xB[rowIdx] = act;
        }
        m = newM;
        totalCols = n + m;
        hasHotLU = false;

        return solveInternal(maxIter, true);
    }

    /**
     * Removes appended cuts beyond targetM (must be >= baseM).
     */
    public void truncateCuts(int targetM) {
        if (targetM < baseM || targetM >= m) {
            return;
        }
        matrix.truncateRows(targetM);
        m = targetM;
        totalCols = n + m;
        // Re-ensure valid basis of size targetM
        boolean[] used = new boolean[totalCols];
        for (int i = 0; i < m; i++) {
            int col = basis[i];
            if (col >= totalCols || used[col]) {
                // Fallback to all logical
                initAllLogicalBasis();
                return;
            }
            used[col] = true;
        }
        Arrays.fill(varStatus, 0, totalCols, BasisSnapshot.AT_LOWER);
        for (int j = 0; j < totalCols; j++) {
            varStatus[j] = chooseInitialNonbasicStatus(j, origCost[j]);
        }
        for (int i = 0; i < m; i++) {
            varStatus[basis[i]] = BasisSnapshot.BASIC;
        }
        hasHotLU = false;
    }

    /**
     * Strong branching probe: temporarily tightens bound on varIdx to [newLb, newUb],
     * runs up to iterLimit dual simplex iterations, and restores exact previous state.
     */
    public LpResult strongBranchProbe(int varIdx, double newLb, double newUb, int iterLimit) {
        if (newLb > newUb + config.primalTol) {
            return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, 0);
        }
        // Save current state
        ensureSbBuffers();
        System.arraycopy(basis, 0, sbSavedBasis, 0, m);
        System.arraycopy(varStatus, 0, sbSavedStatus, 0, totalCols);
        System.arraycopy(dseWeight, 0, sbSavedDse, 0, m);
        System.arraycopy(pi, 0, sbSavedPi, 0, m);
        System.arraycopy(dj, 0, sbSavedDj, 0, totalCols);
        System.arraycopy(xB, 0, sbSavedXb, 0, m);
        System.arraycopy(lb, 0, sbSavedLb, 0, n);
        System.arraycopy(ub, 0, sbSavedUb, 0, n);
        boolean wasHot = hasHotLU;

        // Apply probe bound (sync savedNodeLb/Ub too so Phase 1 restore preserves probe bounds)
        lb[varIdx] = newLb;
        ub[varIdx] = newUb;
        savedNodeLb[varIdx] = newLb;
        savedNodeUb[varIdx] = newUb;
        if (varStatus[varIdx] != BasisSnapshot.BASIC) {
            if (!Double.isInfinite(newLb) && !Double.isInfinite(newUb) && Math.abs(newUb - newLb) <= config.zeroTol) {
                varStatus[varIdx] = BasisSnapshot.FIXED;
            } else if (varStatus[varIdx] == BasisSnapshot.AT_LOWER && Double.isInfinite(newLb)) {
                varStatus[varIdx] = BasisSnapshot.AT_UPPER;
            } else if (varStatus[varIdx] == BasisSnapshot.AT_UPPER && Double.isInfinite(newUb)) {
                varStatus[varIdx] = BasisSnapshot.AT_LOWER;
            }
        }

        // Run short dual simplex probe (always refactorize only if needed, and on restore refactorize if basis changed)
        LpResult res = solveInternal(iterLimit, !hasHotLU);

        // Restore exact state
        boolean basisChanged = false;
        for (int i = 0; i < m; i++) {
            if (basis[i] != sbSavedBasis[i]) {
                basisChanged = true;
                break;
            }
        }
        System.arraycopy(sbSavedBasis, 0, basis, 0, m);
        System.arraycopy(sbSavedStatus, 0, varStatus, 0, totalCols);
        System.arraycopy(sbSavedDse, 0, dseWeight, 0, m);
        System.arraycopy(sbSavedPi, 0, pi, 0, m);
        System.arraycopy(sbSavedDj, 0, dj, 0, totalCols);
        System.arraycopy(sbSavedXb, 0, xB, 0, m);
        System.arraycopy(sbSavedLb, 0, lb, 0, n);
        System.arraycopy(sbSavedUb, 0, ub, 0, n);
        System.arraycopy(sbSavedLb, 0, savedNodeLb, 0, n);
        System.arraycopy(sbSavedUb, 0, savedNodeUb, 0, n);
        if (basisChanged || !wasHot || lu.getEtaCount() > 0) {
            hasHotLU = false;
        }
        return res;
    }

    private void ensureSbBuffers() {
        if (sbSavedBasis == null || sbSavedBasis.length < m) {
            sbSavedBasis = new int[m + 32];
            sbSavedDse = new double[m + 32];
            sbSavedPi = new double[m + 32];
            sbSavedXb = new double[m + 32];
        }
        if (sbSavedStatus == null || sbSavedStatus.length < totalCols) {
            sbSavedStatus = new byte[totalCols + 32];
            sbSavedDj = new double[totalCols + 32];
        }
        if (sbSavedLb == null || sbSavedLb.length < n) {
            sbSavedLb = new double[n];
            sbSavedUb = new double[n];
        }
    }

    /**
     * Extracts tableau row alpha = e_r^T B^{-1} [A, -I] into alphaOut (length totalCols).
     * Note: x_{basis[r]} + sum_{j nonbasic} alphaOut[j] * x_j = 0.
     */
    public void extractTableauRow(int basicRowPos, double[] alphaOut) {
        if (!hasHotLU) {
            refactorizeAndComputeState(true);
        }
        Arrays.fill(rhoWork, 0, m, 0.0);
        rhoWork[basicRowPos] = 1.0;
        lu.btran(rhoWork);
        matrix.computePivotRow(rhoWork, alphaOut, null);
    }

    public double getCurrentVarValue(int col) {
        if (varStatus[col] == BasisSnapshot.AT_LOWER || varStatus[col] == BasisSnapshot.FIXED) {
            return lb[col];
        }
        if (varStatus[col] == BasisSnapshot.AT_UPPER) {
            return ub[col];
        }
        if (varStatus[col] == BasisSnapshot.FREE) {
            return 0.0;
        }
        for (int i = 0; i < m; i++) {
            if (basis[i] == col) {
                return xB[i];
            }
        }
        return 0.0;
    }

    private LpResult solveInternal(int maxIter, boolean needRefactor) {
        System.arraycopy(origCost, 0, cost, 0, totalCols);
        perturbed = false;

        if (needRefactor || !hasHotLU) {
            if (!refactorizeAndComputeState(true)) {
                return new LpResult(LpStatus.NUMERICAL_ERROR, Double.NaN, null, null, 0);
            }
        } else {
            computeDualsAndReducedCosts();
            computeBasicValues();
        }

        // Flip any doubly-bounded nonbasics to ensure dual feasibility where possible
        boolean anyDualInfeas = enforceDualFeasibilityByFlipping();

        int totalIter = 0;

        if (anyDualInfeas) {
            // Run Maros bounded Dual Phase 1
            LpStatus p1Status = runDualPhaseOne(maxIter - totalIter);
            if (p1Status == LpStatus.ITERATION_LIMIT) {
                return new LpResult(LpStatus.ITERATION_LIMIT, Double.NaN, null, captureBasis(), totalIter);
            }
            if (p1Status == LpStatus.UNBOUNDED) {
                // Original problem is dual infeasible: distinguish INFEASIBLE vs UNBOUNDED
                // by solving with zero objective
                LpStatus feasCheck = checkPrimalFeasibilityWithZeroCost(maxIter);
                if (feasCheck == LpStatus.INFEASIBLE) {
                    return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, totalIter);
                }
                if (feasCheck == LpStatus.OPTIMAL) {
                    return new LpResult(LpStatus.UNBOUNDED, Double.NEGATIVE_INFINITY, null, null, totalIter);
                }
                return new LpResult(feasCheck, Double.NaN, null, null, totalIter);
            }
            if (p1Status != LpStatus.OPTIMAL) {
                return new LpResult(p1Status, Double.NaN, null, null, totalIter);
            }
            // Restore original bounds & re-sync nonbasic statuses from Phase 1 reduced costs
            System.arraycopy(savedNodeLb, 0, lb, 0, n);
            System.arraycopy(savedNodeUb, 0, ub, 0, n);
            if (model.numRows > 0) {
                for (int i = 0; i < baseM; i++) {
                    lb[n + i] = model.rowLhs[i];
                    ub[n + i] = model.rowRhs[i];
                }
            }
            // Note: cut bounds in lb/ub[n+baseM .. totalCols-1] were already stored in lb/ub!
            restoreStatusesAfterPhaseOne();
            computeBasicValues();
        }

        // Run Dual Phase 2
        int[] iterOut = new int[1];
        LpStatus status = runDualLoop(maxIter - totalIter, false, iterOut);
        totalIter += iterOut[0];

        if (perturbed && status == LpStatus.OPTIMAL) {
            // Remove cost perturbation and clean up any reduced-cost infeasibility
            perturbed = false;
            System.arraycopy(origCost, 0, cost, 0, totalCols);
            if (!refactorizeAndComputeState(false)) {
                return new LpResult(LpStatus.NUMERICAL_ERROR, Double.NaN, null, null, totalIter);
            }
            boolean stillDualInfeas = enforceDualFeasibilityByFlipping();
            if (stillDualInfeas) {
                // Re-run short Phase 1 + Phase 2 without perturbation
                LpStatus p1 = runDualPhaseOne(Math.max(200, maxIter - totalIter));
                if (p1 == LpStatus.UNBOUNDED) {
                    LpStatus feasCheck = checkPrimalFeasibilityWithZeroCost(Math.max(200, maxIter - totalIter));
                    if (feasCheck == LpStatus.INFEASIBLE) {
                        return new LpResult(LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, totalIter);
                    }
                    return new LpResult(LpStatus.UNBOUNDED, Double.NEGATIVE_INFINITY, null, null, totalIter);
                } else if (p1 != LpStatus.OPTIMAL) {
                    return new LpResult(p1, Double.NaN, null, null, totalIter);
                }
                System.arraycopy(savedNodeLb, 0, lb, 0, n);
                System.arraycopy(savedNodeUb, 0, ub, 0, n);
                restoreStatusesAfterPhaseOne();
                computeBasicValues();
            }
            int[] cleanupIter = new int[1];
            int cleanupCap = Math.min(Math.max(200, maxIter - totalIter), Math.max(500, 4 * m));
            status = runDualLoop(cleanupCap, true, cleanupIter);
            totalIter += cleanupIter[0];
        }

        if (status != LpStatus.OPTIMAL) {
            return new LpResult(status,
                    status == LpStatus.INFEASIBLE ? Double.POSITIVE_INFINITY : Double.NaN,
                    null, captureBasis(), totalIter);
        }

        // Extract primal structural vector and exact objective
        double[] x = new double[n];
        for (int j = 0; j < n; j++) {
            x[j] = getNonbasicOrZero(j);
        }
        for (int i = 0; i < m; i++) {
            int col = basis[i];
            if (col < n) {
                x[col] = xB[i];
            }
        }
        double obj = model.objOffset;
        for (int j = 0; j < n; j++) {
            obj += origCost[j] * x[j];
        }
        // Refresh exact dual multipliers pi and reduced costs dj from final LU basis and verify soundness
        if (lu.isSingular()) {
            return new LpResult(LpStatus.NUMERICAL_ERROR, Double.NaN, null, null, totalIter);
        }
        computeDualsAndReducedCosts();
        double maxPi = 0.0;
        for (int i = 0; i < m; i++) {
            double ap = Math.abs(pi[i]);
            if (ap > maxPi) {
                maxPi = ap;
            }
        }
        for (int j = 0; j < totalCols; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED) {
                continue;
            }
            double dCheckTol = 1e-4 * (1.0 + Math.abs(origCost[j])) + 1e-10 * maxPi;
            if ((st == BasisSnapshot.AT_LOWER && dj[j] < -dCheckTol)
                    || (st == BasisSnapshot.AT_UPPER && dj[j] > dCheckTol)
                    || (st == BasisSnapshot.FREE && Math.abs(dj[j]) > dCheckTol)) {
                return new LpResult(LpStatus.NUMERICAL_ERROR, Double.NaN, null, null, totalIter);
            }
        }
        double[] dualVals = (model.numRows > 0) ? Arrays.copyOf(pi, model.numRows) : new double[0];
        double[] redCosts = Arrays.copyOf(dj, n);
        return new LpResult(LpStatus.OPTIMAL, obj, x, captureBasis(), totalIter, dualVals, redCosts);
    }

    private double getNonbasicOrZero(int j) {
        if (varStatus[j] == BasisSnapshot.AT_LOWER || varStatus[j] == BasisSnapshot.FIXED) {
            return lb[j];
        }
        if (varStatus[j] == BasisSnapshot.AT_UPPER) {
            return ub[j];
        }
        return 0.0;
    }

    private boolean enforceDualFeasibilityByFlipping() {
        boolean anyInfeas = false;
        boolean flipped = false;
        double dTol = config.dualTol;
        for (int j = 0; j < totalCols; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED) {
                continue;
            }
            double d = dj[j];
            boolean finiteLb = !Double.isInfinite(lb[j]);
            boolean finiteUb = !Double.isInfinite(ub[j]);
            if (st == BasisSnapshot.AT_LOWER && d < -dTol) {
                if (finiteUb) {
                    varStatus[j] = BasisSnapshot.AT_UPPER;
                    flipped = true;
                } else {
                    anyInfeas = true;
                }
            } else if (st == BasisSnapshot.AT_UPPER && d > dTol) {
                if (finiteLb) {
                    varStatus[j] = BasisSnapshot.AT_LOWER;
                    flipped = true;
                } else {
                    anyInfeas = true;
                }
            } else if (st == BasisSnapshot.FREE && Math.abs(d) > dTol) {
                anyInfeas = true;
            }
        }
        if (flipped && !anyInfeas) {
            computeBasicValues();
        }
        return anyInfeas;
    }

    private LpStatus runDualPhaseOne(int maxIter) {
        // Save true bounds and costs of all columns (including cuts)
        double[] trueLb = Arrays.copyOf(lb, totalCols);
        double[] trueUb = Arrays.copyOf(ub, totalCols);
        double[] savedCost = Arrays.copyOf(cost, totalCols);
        boolean wasPerturbed = this.perturbed;
        this.perturbed = false;

        // Set Phase 1 bounds in [-1, 1] and place every nonbasic variable at its dual-feasible bound
        for (int j = 0; j < totalCols; j++) {
            boolean fLb = !Double.isInfinite(trueLb[j]);
            boolean fUb = !Double.isInfinite(trueUb[j]);
            if (fLb && fUb) {
                lb[j] = 0.0;
                ub[j] = 0.0;
                if (varStatus[j] != BasisSnapshot.BASIC) {
                    varStatus[j] = BasisSnapshot.FIXED;
                }
            } else if (fLb) {
                lb[j] = 0.0;
                ub[j] = 1.0;
                if (varStatus[j] != BasisSnapshot.BASIC) {
                    varStatus[j] = (dj[j] >= -config.dualTol) ? BasisSnapshot.AT_LOWER : BasisSnapshot.AT_UPPER;
                }
            } else if (fUb) {
                lb[j] = -1.0;
                ub[j] = 0.0;
                if (varStatus[j] != BasisSnapshot.BASIC) {
                    varStatus[j] = (dj[j] <= config.dualTol) ? BasisSnapshot.AT_UPPER : BasisSnapshot.AT_LOWER;
                }
            } else {
                lb[j] = -1.0;
                ub[j] = 1.0;
                if (varStatus[j] != BasisSnapshot.BASIC) {
                    varStatus[j] = (dj[j] >= 0.0) ? BasisSnapshot.AT_LOWER : BasisSnapshot.AT_UPPER;
                }
            }
        }

        computeBasicValues();
        int[] iterOut = new int[1];
        // Allow anti-cycling cost perturbation during Dual Phase 1
        LpStatus p1 = runDualLoop(maxIter, false, iterOut);

        if (this.perturbed && p1 == LpStatus.OPTIMAL) {
            // Remove temporary Phase 1 perturbation and verify exact Phase 1 optimality
            System.arraycopy(savedCost, 0, cost, 0, totalCols);
            this.perturbed = false;
            if (!refactorizeAndComputeState(false)) {
                System.arraycopy(savedCost, 0, cost, 0, totalCols);
                this.perturbed = wasPerturbed;
                System.arraycopy(trueLb, 0, lb, 0, totalCols);
                System.arraycopy(trueUb, 0, ub, 0, totalCols);
                return LpStatus.NUMERICAL_ERROR;
            }
            for (int j = 0; j < totalCols; j++) {
                byte st = varStatus[j];
                if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED) {
                    continue;
                }
                if (st == BasisSnapshot.AT_LOWER && dj[j] < -config.dualTol) {
                    varStatus[j] = BasisSnapshot.AT_UPPER;
                } else if (st == BasisSnapshot.AT_UPPER && dj[j] > config.dualTol) {
                    varStatus[j] = BasisSnapshot.AT_LOWER;
                }
            }
            computeBasicValues();
            int[] cleanupIter = new int[1];
            int p1CleanupCap = Math.min(Math.max(200, maxIter - iterOut[0]), Math.max(500, 4 * m));
            p1 = runDualLoop(p1CleanupCap, true, cleanupIter);
        }

        // Restore exact saved costs and perturbed flag before computing Phase 1 objective
        System.arraycopy(savedCost, 0, cost, 0, totalCols);
        this.perturbed = wasPerturbed;

        // Compute Phase 1 objective: sum_{j in N} d_j * x_j + c_B^T x_B
        double p1Obj = 0.0;
        for (int i = 0; i < m; i++) {
            p1Obj += cost[basis[i]] * xB[i];
        }
        for (int j = 0; j < totalCols; j++) {
            if (varStatus[j] != BasisSnapshot.BASIC) {
                p1Obj += cost[j] * getNonbasicOrZero(j);
            }
        }

        // Restore true bounds before returning (Phase 2 will re-sync statuses)
        System.arraycopy(trueLb, 0, lb, 0, totalCols);
        System.arraycopy(trueUb, 0, ub, 0, totalCols);

        if (p1 != LpStatus.OPTIMAL) {
            return p1;
        }
        if (p1Obj < -10.0 * config.dualTol) {
            return LpStatus.UNBOUNDED;
        }
        return LpStatus.OPTIMAL;
    }

    private void restoreStatusesAfterPhaseOne() {
        for (int j = 0; j < totalCols; j++) {
            if (varStatus[j] == BasisSnapshot.BASIC) {
                continue;
            }
            boolean fLb = !Double.isInfinite(lb[j]);
            boolean fUb = !Double.isInfinite(ub[j]);
            if (fLb && fUb) {
                if (Math.abs(ub[j] - lb[j]) <= config.zeroTol) {
                    varStatus[j] = BasisSnapshot.FIXED;
                } else {
                    varStatus[j] = (dj[j] >= 0.0) ? BasisSnapshot.AT_LOWER : BasisSnapshot.AT_UPPER;
                }
            } else if (fLb) {
                varStatus[j] = BasisSnapshot.AT_LOWER;
            } else if (fUb) {
                varStatus[j] = BasisSnapshot.AT_UPPER;
            } else {
                varStatus[j] = BasisSnapshot.FREE;
            }
        }
    }

    private LpStatus checkPrimalFeasibilityWithZeroCost(int maxIter) {
        double[] savedC = Arrays.copyOf(cost, totalCols);
        Arrays.fill(cost, 0, totalCols, 0.0);
        initAllLogicalBasis();
        if (!refactorizeAndComputeState(true)) {
            System.arraycopy(savedC, 0, cost, 0, totalCols);
            hasHotLU = false;
            return LpStatus.NUMERICAL_ERROR;
        }
        int[] iterOut = new int[1];
        LpStatus st = runDualLoop(maxIter, true, iterOut);
        System.arraycopy(savedC, 0, cost, 0, totalCols);
        hasHotLU = false;
        return st;
    }

    private LpStatus runDualLoop(int maxIter, boolean disablePerturbation, int[] iterOut) {
        int iter = 0;
        int degenCount = 0;
        int perturbLevel = 0;
        double pTol = config.primalTol;
        double dTol = config.dualTol;
        double pivTol = config.pivotTol;

        while (iter < maxIter) {
            boolean useBland = (disablePerturbation && degenCount >= 40)
                    || (perturbLevel >= 3 && degenCount >= 80);

            // 1. Pricing: DSE normally, or exact Bland's rule on persistent unperturbed degeneracy
            int leaveRow = -1;
            double bestScore = 0.0;
            int bestBlandCol = Integer.MAX_VALUE;
            double leaveInfeas = 0.0;
            double leaveDelta = 0.0;

            for (int i = 0; i < m; i++) {
                int col = basis[i];
                double val = xB[i];
                double lo = lb[col];
                double hi = ub[col];
                double infeas = 0.0;
                double delta = 0.0;
                if (!Double.isInfinite(lo) && val < lo - pTol) {
                    infeas = lo - val;
                    delta = 1.0;
                } else if (!Double.isInfinite(hi) && val > hi + pTol) {
                    infeas = val - hi;
                    delta = -1.0;
                }
                if (infeas > 0.0) {
                    if (useBland) {
                        if (col < bestBlandCol) {
                            bestBlandCol = col;
                            leaveRow = i;
                            leaveInfeas = infeas;
                            leaveDelta = delta;
                        }
                    } else {
                        double w = Math.max(1e-6, dseWeight[i]);
                        double score = (infeas * infeas) / w;
                        if (score > bestScore) {
                            bestScore = score;
                            leaveRow = i;
                            leaveInfeas = infeas;
                            leaveDelta = delta;
                        }
                    }
                }
            }

            if (leaveRow < 0) {
                // Optimal under current LU/etas: refactorize and verify true residuals!
                if (lu.getEtaCount() > 0) {
                    if (!refactorizeAndComputeState(false)) {
                        iterOut[0] = iter;
                        return LpStatus.NUMERICAL_ERROR;
                    }
                    boolean recheckInfeas = false;
                    for (int i = 0; i < m; i++) {
                        int col = basis[i];
                        if ((!Double.isInfinite(lb[col]) && xB[i] < lb[col] - pTol)
                                || (!Double.isInfinite(ub[col]) && xB[i] > ub[col] + pTol)) {
                            recheckInfeas = true;
                            break;
                        }
                    }
                    if (recheckInfeas) {
                        continue;
                    }
                }
                iterOut[0] = iter;
                return LpStatus.OPTIMAL;
            }

            // 2. BTRAN e_leaveRow -> rho, update dseWeight[leaveRow], compute pivot row alpha
            Arrays.fill(rhoWork, 0, m, 0.0);
            rhoWork[leaveRow] = 1.0;
            lu.btran(rhoWork);

            double rhoNormSq = 0.0;
            for (int i = 0; i < m; i++) {
                rhoNormSq += rhoWork[i] * rhoWork[i];
            }
            dseWeight[leaveRow] = Math.max(1e-6, rhoNormSq);

            matrix.computePivotRow(rhoWork, alphaWork, null);

            int ghostRejections = 0;
            int candCount = 0;
            int numFlips = 0;
            int enterCol = 0;
            double pivotAlpha = 0.0;
            double pivotFtran = 0.0;

            while (true) {
                // 3. Collect eligible nonbasic variables for ratio test
                candCount = 0;
                for (int j = 0; j < totalCols; j++) {
                    byte st = varStatus[j];
                    if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED) {
                        continue;
                    }
                    double a = alphaWork[j];
                    double s = leaveDelta * a; // negative if AT_LOWER eligible, positive if AT_UPPER eligible
                    if (st == BasisSnapshot.AT_LOWER) {
                        if (s < -pivTol) {
                            double absA = -s;
                            double r = Math.max(0.0, dj[j]) / absA;
                            candCol[candCount] = j;
                            candRatio[candCount] = r;
                            candAbsAlpha[candCount] = absA;
                            candOrder[candCount] = candCount;
                            candCount++;
                        }
                    } else if (st == BasisSnapshot.AT_UPPER) {
                        if (s > pivTol) {
                            double absA = s;
                            double r = Math.max(0.0, -dj[j]) / absA;
                            candCol[candCount] = j;
                            candRatio[candCount] = r;
                            candAbsAlpha[candCount] = absA;
                            candOrder[candCount] = candCount;
                            candCount++;
                        }
                    } else if (st == BasisSnapshot.FREE) {
                        double absA = Math.abs(s);
                        if (absA > pivTol) {
                            candCol[candCount] = j;
                            candRatio[candCount] = 0.0;
                            candAbsAlpha[candCount] = absA;
                            candOrder[candCount] = candCount;
                            candCount++;
                        }
                    }
                }

                if (candCount == 0) {
                    // Retry after fresh refactorization before declaring infeasibility
                    if (lu.getEtaCount() > 0) {
                        if (!refactorizeAndComputeState(false)) {
                            iterOut[0] = iter;
                            return LpStatus.NUMERICAL_ERROR;
                        }
                        candCount = -1; // signal outer continue
                        break;
                    }
                    iterOut[0] = iter;
                    if (lu.isSingular() || ghostRejections > 0 || hasTinyEligiblePivot(leaveDelta, pTol, pivTol)) {
                        return LpStatus.NUMERICAL_ERROR;
                    }
                    return LpStatus.INFEASIBLE;
                }

                // 4. BFRT + Harris two-pass selection (or Bland's rule on persistent degeneracy)
                sortCandidatesByRatio(candCount);

                double remainingInfeas = leaveInfeas;
                numFlips = 0;
                double thetaStop = candRatio[candOrder[0]];
                int enterIdx;

                if (useBland) {
                    enterIdx = candOrder[0];
                    int minCol = candCol[enterIdx];
                    for (int k = 1; k < candCount; k++) {
                        int idx = candOrder[k];
                        if (candRatio[idx] <= thetaStop + 1e-12) {
                            if (candCol[idx] < minCol) {
                                minCol = candCol[idx];
                                enterIdx = idx;
                            }
                        } else {
                            break;
                        }
                    }
                } else {
                    for (int k = 0; k < candCount; k++) {
                        int idx = candOrder[k];
                        int col = candCol[idx];
                        thetaStop = candRatio[idx];

                        boolean canFlip = varStatus[col] != BasisSnapshot.FREE
                                && !Double.isInfinite(lb[col])
                                && !Double.isInfinite(ub[col])
                                && numFlips < 20;
                        if (canFlip) {
                            double range = ub[col] - lb[col];
                            double slopeReduction = candAbsAlpha[idx] * range;
                            if (remainingInfeas - slopeReduction > pTol) {
                                remainingInfeas -= slopeReduction;
                                numFlips++;
                                continue;
                            }
                        }
                        break;
                    }

                    if (numFlips >= candCount) {
                        if (lu.getEtaCount() > 0) {
                            if (!refactorizeAndComputeState(false)) {
                                iterOut[0] = iter;
                                return LpStatus.NUMERICAL_ERROR;
                            }
                            candCount = -1; // signal outer continue
                            break;
                        }
                        iterOut[0] = iter;
                        if (lu.isSingular() || ghostRejections > 0 || hasTinyEligiblePivot(leaveDelta, pTol, pivTol)) {
                            return LpStatus.NUMERICAL_ERROR;
                        }
                        return LpStatus.INFEASIBLE;
                    }

                    // Harris Pass 2 among remaining candidates (k >= numFlips) within relaxed threshold
                    enterIdx = candOrder[numFlips];
                    double bestAbsAlpha = candAbsAlpha[enterIdx];
                    for (int k = numFlips + 1; k < candCount; k++) {
                        int idx = candOrder[k];
                        int col = candCol[idx];
                        double dAbs = (varStatus[col] == BasisSnapshot.FREE) ? 0.0
                                : (varStatus[col] == BasisSnapshot.AT_LOWER ? dj[col] : -dj[col]);
                        double relaxedRatio = Math.max(0.0, dAbs - dTol) / candAbsAlpha[idx];
                        if (relaxedRatio <= thetaStop + 1e-12) {
                            if (candAbsAlpha[idx] > bestAbsAlpha) {
                                bestAbsAlpha = candAbsAlpha[idx];
                                enterIdx = idx;
                            }
                        } else if (candRatio[idx] > thetaStop + dTol / pivTol) {
                            break;
                        }
                    }
                }

                enterCol = candCol[enterIdx];
                pivotAlpha = alphaWork[enterCol];

                // 5. FTRAN entering column a_enterCol -> ftranWork
                matrix.extractCol(enterCol, ftranWork);
                lu.ftran(ftranWork);
                pivotFtran = ftranWork[leaveRow];

                // Stability check: verify FTRAN pivot matches BTRAN pivot and remains eligible
                double pivTolRel = Math.max(1e-8, 1e-5 * Math.max(Math.abs(pivotAlpha), Math.abs(pivotFtran)));
                double sFtran = leaveDelta * pivotFtran;
                boolean ftranIneligible = (varStatus[enterCol] == BasisSnapshot.AT_LOWER && sFtran > -pivTol)
                        || (varStatus[enterCol] == BasisSnapshot.AT_UPPER && sFtran < pivTol)
                        || (varStatus[enterCol] == BasisSnapshot.FREE && Math.abs(sFtran) < pivTol);
                if (ftranIneligible || Math.abs(pivotFtran - pivotAlpha) > pivTolRel) {
                    if (lu.getEtaCount() > 0) {
                        if (!refactorizeAndComputeState(false)) {
                            iterOut[0] = iter;
                            return LpStatus.NUMERICAL_ERROR;
                        }
                        candCount = -1; // signal outer continue
                        break;
                    }
                    if (ftranIneligible) {
                        if (ghostRejections < 4) {
                            alphaWork[enterCol] = 0.0;
                            ghostRejections++;
                            continue;
                        }
                        iterOut[0] = iter;
                        return LpStatus.NUMERICAL_ERROR;
                    }
                }
                break;
            }
            if (candCount < 0) {
                continue;
            }

            // Compute dual step theta >= 0
            double theta;
            if (varStatus[enterCol] == BasisSnapshot.FREE) {
                theta = 0.0;
            } else if (varStatus[enterCol] == BasisSnapshot.AT_LOWER) {
                theta = Math.max(0.0, dj[enterCol] / Math.abs(pivotAlpha));
            } else {
                theta = Math.max(0.0, -dj[enterCol] / Math.abs(pivotAlpha));
            }

            // Apply BFRT flips to xB and varStatus
            if (numFlips > 0) {
                Arrays.fill(flipRhsWork, 0, m, 0.0);
                for (int k = 0; k < numFlips; k++) {
                    int fCol = candCol[candOrder[k]];
                    double range = ub[fCol] - lb[fCol];
                    double deltaX;
                    if (varStatus[fCol] == BasisSnapshot.AT_LOWER) {
                        deltaX = range;
                        varStatus[fCol] = BasisSnapshot.AT_UPPER;
                    } else {
                        deltaX = -range;
                        varStatus[fCol] = BasisSnapshot.AT_LOWER;
                    }
                    matrix.axpyCol(fCol, deltaX, flipRhsWork);
                }
                lu.ftran(flipRhsWork);
                for (int i = 0; i < m; i++) {
                    xB[i] -= flipRhsWork[i];
                }
            }

            // 6. Compute tau = B^-1 rho for exact DSE update
            System.arraycopy(rhoWork, 0, tauWork, 0, m);
            lu.ftran(tauWork);

            // Update primal basic values xB
            int leaveCol = basis[leaveRow];
            double targetLeaveVal = (leaveDelta > 0.0) ? lb[leaveCol] : ub[leaveCol];
            double deltaLeave = targetLeaveVal - xB[leaveRow]; // x_br_new - x_br_old
            double deltaEnter = -deltaLeave / pivotFtran;

            double enterOldVal = getNonbasicOrZero(enterCol);
            double enterNewVal = enterOldVal + deltaEnter;

            for (int i = 0; i < m; i++) {
                if (i != leaveRow) {
                    xB[i] -= ftranWork[i] * deltaEnter;
                }
            }
            xB[leaveRow] = enterNewVal;

            // Update dual variables pi and reduced costs dj
            double dualShift = leaveDelta * theta;
            if (dualShift != 0.0) {
                for (int i = 0; i < m; i++) {
                    pi[i] -= dualShift * rhoWork[i];
                }
                for (int j = 0; j < totalCols; j++) {
                    if (varStatus[j] != BasisSnapshot.BASIC) {
                        dj[j] += dualShift * alphaWork[j];
                    }
                }
            }
            dj[leaveCol] = dualShift; // alpha_leaveCol == 1.0
            dj[enterCol] = 0.0;

            // Update DSE weights (Forrest-Goldfarb)
            double wLeave = dseWeight[leaveRow];
            double invPiv = 1.0 / pivotFtran;
            double invPivSq = invPiv * invPiv;
            for (int i = 0; i < m; i++) {
                if (i == leaveRow) {
                    dseWeight[i] = Math.max(1e-6, wLeave * invPivSq);
                } else {
                    double di = ftranWork[i];
                    if (di != 0.0) {
                        double ratio = di * invPiv;
                        double nw = dseWeight[i] - 2.0 * ratio * tauWork[i] + ratio * ratio * wLeave;
                        dseWeight[i] = Math.max(1e-4, nw);
                    }
                }
            }

            // Update basis and statuses
            basis[leaveRow] = enterCol;
            varStatus[enterCol] = BasisSnapshot.BASIC;
            if (!Double.isInfinite(lb[leaveCol]) && !Double.isInfinite(ub[leaveCol])
                    && Math.abs(ub[leaveCol] - lb[leaveCol]) <= config.zeroTol) {
                varStatus[leaveCol] = BasisSnapshot.FIXED;
            } else {
                varStatus[leaveCol] = (leaveDelta > 0.0) ? BasisSnapshot.AT_LOWER : BasisSnapshot.AT_UPPER;
            }

            // Update LU with eta
            lu.update(leaveRow, ftranWork, pivotFtran);

            // Track degeneracy (any zero dual step theta <= 1e-13, including BFRT zero-step flips)
            if (theta <= 1e-13) {
                degenCount++;
                if (!disablePerturbation) {
                    if (perturbLevel == 0 && degenCount >= 25) {
                        applyCostPerturbation(1e-7, 1);
                        perturbLevel = 1;
                        degenCount = 0;
                    } else if (perturbLevel == 1 && degenCount >= 60) {
                        applyCostPerturbation(1e-6, 2);
                        perturbLevel = 2;
                        degenCount = 0;
                    } else if (perturbLevel == 2 && degenCount >= 100) {
                        applyCostPerturbation(1e-5, 3);
                        perturbLevel = 3;
                        degenCount = 0;
                    }
                }
            } else {
                degenCount = 0;
            }

            iter++;
            if (lu.needsRefactor()) {
                if (!refactorizeAndComputeState(false)) {
                    iterOut[0] = iter;
                    return LpStatus.NUMERICAL_ERROR;
                }
            }
        }

        iterOut[0] = iter;
        return LpStatus.ITERATION_LIMIT;
    }

    private void applyCostPerturbation(double baseScale, int seed) {
        perturbed = true;
        for (int j = 0; j < totalCols; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED || st == BasisSnapshot.FREE) {
                continue;
            }
            // Deterministic low-collision pseudo-random perturbation pushing reduced cost deeper into feasibility
            int h = ((j + 1) * 0x9E3779B1 + seed * 0x3C6EF372) & 0xFFFF;
            double jitter = 0.5 + (h / 65535.0);
            double mag = baseScale * (1.0 + Math.abs(cost[j])) * jitter;
            if (st == BasisSnapshot.AT_LOWER) {
                cost[j] += mag;
                dj[j] += mag;
            } else if (st == BasisSnapshot.AT_UPPER) {
                cost[j] -= mag;
                dj[j] -= mag;
            }
        }
    }

    private void sortCandidatesByRatio(int count) {
        if (count <= 1) {
            return;
        }
        if (count <= 32) {
            for (int i = 1; i < count; i++) {
                int key = candOrder[i];
                double keyR = candRatio[key];
                int j = i - 1;
                while (j >= 0 && candRatio[candOrder[j]] > keyR) {
                    candOrder[j + 1] = candOrder[j];
                    j--;
                }
                candOrder[j + 1] = key;
            }
            return;
        }
        mergeSortCandidates(0, count);
    }

    private void mergeSortCandidates(int start, int end) {
        if (end - start <= 16) {
            for (int i = start + 1; i < end; i++) {
                int key = candOrder[i];
                double keyR = candRatio[key];
                int j = i - 1;
                while (j >= start && candRatio[candOrder[j]] > keyR) {
                    candOrder[j + 1] = candOrder[j];
                    j--;
                }
                candOrder[j + 1] = key;
            }
            return;
        }
        int mid = (start + end) >>> 1;
        mergeSortCandidates(start, mid);
        mergeSortCandidates(mid, end);
        System.arraycopy(candOrder, start, tmpSortOrder, start, end - start);
        int i = start;
        int j = mid;
        int k = start;
        while (i < mid && j < end) {
            if (candRatio[tmpSortOrder[i]] <= candRatio[tmpSortOrder[j]]) {
                candOrder[k++] = tmpSortOrder[i++];
            } else {
                candOrder[k++] = tmpSortOrder[j++];
            }
        }
        while (i < mid) {
            candOrder[k++] = tmpSortOrder[i++];
        }
        while (j < end) {
            candOrder[k++] = tmpSortOrder[j++];
        }
    }

    /**
     * Checks whether any eligible nonbasic variable was skipped solely because its pivot
     * fell just below pivTol (1e-9) yet stays well above IEEE cancellation noise, in which case
     * declaring INFEASIBLE is unsafe and NUMERICAL_ERROR should trigger a clean retry/fallback.
     */
    private boolean hasTinyEligiblePivot(double leaveDelta, double pTol, double pivTol) {
        double maxAlpha = 0.0;
        for (int j = 0; j < totalCols; j++) {
            double aa = Math.abs(alphaWork[j]);
            if (aa > maxAlpha) {
                maxAlpha = aa;
            }
        }
        double noiseFloor = Math.max(1e-12, 1e-12 * maxAlpha);
        if (noiseFloor >= pivTol) {
            return false;
        }
        for (int j = 0; j < totalCols; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FIXED) {
                continue;
            }
            double s = leaveDelta * alphaWork[j];
            double absS = 0.0;
            if (st == BasisSnapshot.AT_LOWER && s < -noiseFloor && s >= -pivTol) {
                absS = -s;
            } else if (st == BasisSnapshot.AT_UPPER && s > noiseFloor && s <= pivTol) {
                absS = s;
            } else if (st == BasisSnapshot.FREE && Math.abs(s) > noiseFloor && Math.abs(s) <= pivTol) {
                return true;
            }
            if (absS > 0.0) {
                if (Double.isInfinite(lb[j]) || Double.isInfinite(ub[j])) {
                    return true;
                }
                if (absS * (ub[j] - lb[j]) > pTol) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Refactorizes the current basis and refreshes duals/primals.
     * When allowRepair is false (mid-Dual-Simplex loop), a singular basis is never silently
     * patched (which would break dual feasibility or yield corrupted LU solves); instead
     * returns false so the caller aborts with NUMERICAL_ERROR for a clean cold-start/fallback.
     */
    private boolean refactorizeAndComputeState(boolean allowRepair) {
        boolean ok = lu.factorize(matrix, basis, m);
        if (!ok) {
            if (!allowRepair) {
                hasHotLU = false;
                return false;
            }
            repairSingularBasis();
            ok = lu.factorize(matrix, basis, m);
            if (!ok) {
                initAllLogicalBasis();
                ok = lu.factorize(matrix, basis, m);
                if (!ok) {
                    hasHotLU = false;
                    return false;
                }
            }
        }
        hasHotLU = !lu.isSingular();
        if (!hasHotLU) {
            return false;
        }
        computeDualsAndReducedCosts();
        computeBasicValues();
        for (int i = 0; i < m; i++) {
            if (dseWeight[i] < 1e-4 || Double.isNaN(dseWeight[i]) || Double.isInfinite(dseWeight[i])) {
                dseWeight[i] = 1.0;
            }
        }
        return true;
    }

    private void repairSingularBasis() {
        boolean[] basicPresent = new boolean[totalCols];
        for (int i = 0; i < m; i++) {
            if (basis[i] >= 0 && basis[i] < totalCols) {
                basicPresent[basis[i]] = true;
            }
        }
        int[] singPos = lu.getSingularPositions();
        boolean[] rowCovered = new boolean[m];
        for (int i = 0; i < m; i++) {
            boolean isSing = false;
            for (int s : singPos) {
                if (s == i) {
                    isSing = true;
                    break;
                }
            }
            if (!isSing && basis[i] >= n) {
                rowCovered[basis[i] - n] = true;
            }
        }

        int nextRow = 0;
        for (int pos : singPos) {
            int oldCol = basis[pos];
            while (nextRow < m && (rowCovered[nextRow] || basicPresent[n + nextRow])) {
                nextRow++;
            }
            if (nextRow < m) {
                basicPresent[oldCol] = false;
                varStatus[oldCol] = chooseInitialNonbasicStatus(oldCol, origCost[oldCol]);
                basis[pos] = n + nextRow;
                varStatus[n + nextRow] = BasisSnapshot.BASIC;
                basicPresent[n + nextRow] = true;
                rowCovered[nextRow] = true;
                dseWeight[pos] = 1.0;
            } else {
                initAllLogicalBasis();
                return;
            }
        }
    }

    private void computeDualsAndReducedCosts() {
        for (int i = 0; i < m; i++) {
            pi[i] = cost[basis[i]];
        }
        lu.btran(pi);

        for (int j = 0; j < totalCols; j++) {
            if (varStatus[j] == BasisSnapshot.BASIC) {
                dj[j] = 0.0;
            } else {
                dj[j] = cost[j] - matrix.dotCol(j, pi);
            }
        }
    }

    private void computeBasicValues() {
        Arrays.fill(rhsWork, 0, m, 0.0);
        for (int j = 0; j < totalCols; j++) {
            byte st = varStatus[j];
            if (st == BasisSnapshot.BASIC || st == BasisSnapshot.FREE) {
                continue;
            }
            double val = (st == BasisSnapshot.AT_UPPER) ? ub[j] : lb[j];
            if (val != 0.0 && !Double.isInfinite(val)) {
                matrix.axpyCol(j, -val, rhsWork);
            }
        }
        lu.ftran(rhsWork);
        System.arraycopy(rhsWork, 0, xB, 0, m);
    }
}
