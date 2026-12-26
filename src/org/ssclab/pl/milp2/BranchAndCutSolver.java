package org.ssclab.pl.milp2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.ssclab.pl.milp.SolutionType;
import org.ssclab.pl.milp.StrategyProfile;

/**
 * Parallel Branch-and-Cut MILP solver engine.
 * Combines Presolve, Revised Dual Simplex with Warm-Start & Sparse LU,
 * Multi-family Cut Generation (GMI, MIR, Lifted Cover, Clique, Flow Cover),
 * Primal Heuristics (Rounding, Diving, Feasibility Pump),
 * Reliability Branching, and Hybrid Best-Bound/Best-Estimate Parallel Search.
 */
public final class BranchAndCutSolver {

    public static final class SolveOutcome {
        public final SolutionType status;
        public final double[] relaxedValues;
        public final double[] incumbentValues;
        public final SolverStats stats;

        public SolveOutcome(SolutionType status, double[] relaxedValues, double[] incumbentValues, SolverStats stats) {
            this.status = status;
            this.relaxedValues = relaxedValues;
            this.incumbentValues = incumbentValues;
            this.stats = stats;
        }
    }

    private final MipModel originalModel;
    private final SolverConfig config;
    private final SolverStats stats;

    private MipModel treeModel;
    private int[][] propColRows;
    private Presolver.PostsolveMap postMap;
    private Presolver.ConflictGraph conflictGraph;
    private Map<Integer, Presolver.VubInfo> vubMap;
    private PseudoCostTable pseudoCosts;
    private NodeQueue queue;
    private boolean pureIntegerObjective;

    private double[] relaxedValues;
    private volatile double[] incumbentValues;
    private double incumbentInternalObj = Double.POSITIVE_INFINITY;
    private volatile double globalCutoff = Double.POSITIVE_INFINITY;
    private final AtomicBoolean hitMaxSimplex = new AtomicBoolean(false);
    private final AtomicBoolean workerError = new AtomicBoolean(false);
    private final AtomicReference<Throwable> workerFailure = new AtomicReference<>(null);
    private final AtomicBoolean rinsRunning = new AtomicBoolean(false);
    private final AtomicLong nextRinsNode = new AtomicLong(250L);
    private final AtomicLong incumbentVersion = new AtomicLong(0L);
    private StrategyProfile resolvedProfile = StrategyProfile.BALANCED;
    private ModelFeatures extractedFeatures;
    private volatile double minUnresolvedBound = Double.POSITIVE_INFINITY;
    private final Object unresolvedLock = new Object();
    private DualSimplexSolver polishSolver;
    private BasisSnapshot polishBaseSnap;

    public BranchAndCutSolver(MipModel originalModel, SolverConfig config) {
        this.originalModel = originalModel;
        this.config = config;
        this.stats = new SolverStats();
    }

    public SolveOutcome solve() {
        long totalStart = System.nanoTime();
        try {
            return solveInternal();
        } finally {
            stats.totalTimeNanos = System.nanoTime() - totalStart;
        }
    }

    private SolveOutcome solveInternal() {
        // 1. Solve root LP on original model to populate getRelaxedSolution() and test trivial integrality
        // Cap the direct unpresolved LP attempt so a poorly conditioned unpresolved LP never stalls before presolve
        int origDirectIterCap = Math.min(config.maxLpIterations, Math.max(25_000, 10 * originalModel.numRows));
        DualSimplexSolver origSolver = new DualSimplexSolver(originalModel, config);
        long tLp = System.nanoTime();
        DualSimplexSolver.LpResult origRoot = origSolver.solveInitial(origDirectIterCap);
        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
        stats.lpSolves.incrementAndGet();
        stats.simplexIterations.addAndGet(origRoot.iterations);

        if (origRoot.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
            return new SolveOutcome(SolutionType.VUOTUM, null, null, stats);
        }
        if (origRoot.status == DualSimplexSolver.LpStatus.UNBOUNDED) {
            return new SolveOutcome(SolutionType.ILLIMITATUM, null, null, stats);
        }
        if (origRoot.status == DualSimplexSolver.LpStatus.ITERATION_LIMIT
                && origDirectIterCap == config.maxLpIterations) {
            return new SolveOutcome(SolutionType.MAX_ITERATIUM, null, null, stats);
        }
        if (origRoot.status != DualSimplexSolver.LpStatus.OPTIMAL || origRoot.primalValues == null) {
            origRoot = solveModelLpFallback(originalModel, originalModel.lb, originalModel.ub, Double.NEGATIVE_INFINITY);
            if (origRoot.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                return new SolveOutcome(SolutionType.VUOTUM, null, null, stats);
            }
            if (origRoot.status == DualSimplexSolver.LpStatus.UNBOUNDED) {
                return new SolveOutcome(SolutionType.ILLIMITATUM, null, null, stats);
            }
            if (origRoot.status == DualSimplexSolver.LpStatus.ITERATION_LIMIT
                    && origDirectIterCap == config.maxLpIterations) {
                return new SolveOutcome(SolutionType.MAX_ITERATIUM, null, null, stats);
            }
        }

        if (origRoot.status == DualSimplexSolver.LpStatus.OPTIMAL) {
            relaxedValues = Arrays.copyOf(origRoot.primalValues, originalModel.numVars);
            stats.rootRelaxedObj = originalModel.toOriginalObjective(origRoot.objVal);
            this.polishSolver = origSolver;
            this.polishBaseSnap = origRoot.basis;

            // Check if relaxed solution is already integer/SOS/semicont feasible (MUST verify BEFORE snapping!)
            if (originalModel.verifyFeasibility(relaxedValues, config)) {
                double[] polished = polishFixedIntegerSolution(relaxedValues);
                incumbentValues = (polished != null) ? polished : Arrays.copyOf(relaxedValues, originalModel.numVars);
                double obj = originalModel.evaluateOriginalObjective(incumbentValues);
                incumbentInternalObj = originalModel.toInternalObjective(obj);
                stats.incumbentObj = obj;
                stats.bestBound = obj;
                SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
                return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
            }
        }

        if (stats.lpSolves.get() >= config.maxSimplexes) {
            return new SolveOutcome(SolutionType.MAX_NUM_SIMPLEX, relaxedValues, null, stats);
        }

        // 2. Presolve
        Presolver.PresolveResult pres = Presolver.presolve(originalModel, config, stats);
        if (pres.infeasible) {
            return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
        }

        MipModel pModel = pres.presolvedModel;
        this.postMap = pres.postsolveMap;
        this.conflictGraph = pres.conflictGraph;
        this.vubMap = pres.vubMap;
        this.pureIntegerObjective = pModel.hasPureIntegerObjective();

        // Handle case where presolve fixed all variables
        if (pModel.numVars == 0) {
            double[] origSol = postMap.unmapSolution(new double[0]);
            originalModel.snapIntegers(origSol);
            if (originalModel.verifyFeasibility(origSol, config)) {
                incumbentValues = origSol;
                double obj = originalModel.evaluateOriginalObjective(origSol);
                incumbentInternalObj = originalModel.toInternalObjective(obj);
                stats.incumbentObj = obj;
                stats.bestBound = obj;
                SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
                return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
            }
            return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
        }

        // 3. Solve presolved root LP
        DualSimplexSolver rootSolver = new DualSimplexSolver(pModel, config);
        tLp = System.nanoTime();
        DualSimplexSolver.LpResult pRoot = rootSolver.solveInitial(config.maxLpIterations);
        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
        stats.lpSolves.incrementAndGet();
        stats.simplexIterations.addAndGet(pRoot.iterations);
        stats.nodesExplored.incrementAndGet();

        if (pRoot.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
            return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
        }
        if (pRoot.status == DualSimplexSolver.LpStatus.UNBOUNDED) {
            return new SolveOutcome(SolutionType.ILLIMITATUM, relaxedValues, null, stats);
        }
        if (pRoot.status == DualSimplexSolver.LpStatus.ITERATION_LIMIT) {
            return new SolveOutcome(SolutionType.MAX_ITERATIUM, relaxedValues, null, stats);
        }
        if (pRoot.status != DualSimplexSolver.LpStatus.OPTIMAL || pRoot.primalValues == null) {
            pRoot = solveModelLpFallback(pModel, pModel.lb, pModel.ub, Double.NEGATIVE_INFINITY);
            if (pRoot.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
            }
            if (pRoot.status == DualSimplexSolver.LpStatus.UNBOUNDED) {
                return new SolveOutcome(SolutionType.ILLIMITATUM, relaxedValues, null, stats);
            }
            if (pRoot.status == DualSimplexSolver.LpStatus.ITERATION_LIMIT) {
                return new SolveOutcome(SolutionType.MAX_ITERATIUM, relaxedValues, null, stats);
            }
            if (pRoot.status != DualSimplexSolver.LpStatus.OPTIMAL || pRoot.primalValues == null) {
                throw new IllegalStateException("Unrecoverable numerical error at presolved root LP: " + pRoot.status);
            }
        }

        double[] rootLb = pModel.copyLb();
        double[] rootUb = pModel.copyUb();

        // 3b. Extract structural + Root-LP features and resolve strategy profile BEFORE Root Cut Loop
        if (config.extractFeatures || config.strategyProfile == StrategyProfile.AUTO) {
            this.extractedFeatures = FeatureExtractor.extract(
                    originalModel, pModel, conflictGraph, vubMap, pRoot, config);
            stats.modelFeatures = this.extractedFeatures;
        }
        if (config.strategyProfile == StrategyProfile.AUTO) {
            BayesianStrategySelector.SelectionResult sel =
                    BayesianStrategySelector.select(this.extractedFeatures);
            this.resolvedProfile = sel.profile;
        } else {
            this.resolvedProfile = (config.strategyProfile != null)
                    ? config.strategyProfile
                    : StrategyProfile.BALANCED;
        }
        config.applyProfile(this.resolvedProfile);
        stats.resolvedProfile = this.resolvedProfile;
        stats.dynamicAdaptationEnabled = config.enableDynamicAdaptation;
        this.nextRinsNode.set(Math.max(1L, config.rinsFirstNode));
        this.queue = new NodeQueue(
                config.justTakeFeasible,
                config.baseEstimatePeriod,
                config.enableDynamicAdaptation);

        // Check rounding heuristic immediately
        if (config.enableHeuristics) {
            double[] rCand = PrimalHeuristics.tryRounding(pModel, originalModel, postMap, pRoot.primalValues, rootLb, rootUb, config);
            if (rCand != null) {
                tryUpdateIncumbent(rCand, true);
                if (config.justTakeFeasible && incumbentValues != null) {
                    return new SolveOutcome(SolutionType.FEASIBLE, relaxedValues, incumbentValues, stats);
                }
            }
        }

        // Check exact feasibility at presolved root BEFORE snapping (polishing snaps and re-verifies)
        double[] pSnapOrig = postMap.unmapSolution(pRoot.primalValues);
        if (originalModel.verifyFeasibility(pSnapOrig, config) && tryUpdateIncumbent(pSnapOrig, false)) {
            if (pRoot.objVal >= globalCutoff - 1e-9) {
                stats.bestBound = originalModel.toOriginalObjective(pRoot.objVal);
                SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
                return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
            }
        }

        // 4. Root Cut Loop (profile-scaled soft cap; dynamically extended up to maxHardRootCuts for sparse cuts)
        List<Cut> rootCuts = new ArrayList<>();
        int baseSoft = Math.min(120, Math.max(40, pModel.numRows / 2));
        int softRootCutCap = Math.max(20, (int) Math.round(baseSoft * config.rootCutSoftCapScale));
        int hardRootCutCap = Math.min(config.maxHardRootCuts, Math.max(softRootCutCap, pModel.numRows));
        if (config.enableCuts && pRoot.basis != null && pModel.numRows > 0 && pModel.hasIntegerOrBinaryVars()) {
            CutManager rootCutMgr = new CutManager(pModel, config, conflictGraph, vubMap, stats);
            double prevObj = pRoot.objVal;
            int stallCount = 0;
            boolean lastRoundStrong = false;

            for (int round = 0; round < config.maxCutRoundsRoot; round++) {
                if (pRoot.objVal >= globalCutoff - 1e-9
                        || stats.lpSolves.get() >= config.maxSimplexes
                        || rootCuts.size() >= hardRootCutCap
                        || (rootCuts.size() >= softRootCutCap && !lastRoundStrong)) {
                    break;
                }
                List<Cut> newCuts = rootCutMgr.separate(rootSolver, pRoot.primalValues, rootLb, rootUb, true);
                if (rootCuts.size() >= softRootCutCap && !newCuts.isEmpty()) {
                    // Beyond the soft cap, only keep sparse cuts (<= 32 nnz) to keep child LP factorizations fast
                    List<Cut> sparse = new ArrayList<>(newCuts.size());
                    for (Cut c : newCuts) {
                        if (c.cols.length <= 32) {
                            sparse.add(c);
                        }
                    }
                    newCuts = sparse;
                }
                if (newCuts.isEmpty()) {
                    break;
                }
                int activeCap = (rootCuts.size() < softRootCutCap || lastRoundStrong) ? hardRootCutCap : softRootCutCap;
                int remainingBudget = activeCap - rootCuts.size();
                if (newCuts.size() > remainingBudget) {
                    newCuts = new ArrayList<>(newCuts.subList(0, remainingBudget));
                }

                tLp = System.nanoTime();
                DualSimplexSolver.LpResult nextRes = rootSolver.addCutsAndReoptimize(newCuts, config.maxLpIterations);
                stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
                stats.lpSolves.incrementAndGet();
                stats.simplexIterations.addAndGet(nextRes.iterations);

                if (nextRes.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                    if (incumbentValues != null) {
                        stats.bestBound = stats.incumbentObj;
                        return new SolveOutcome(SolutionType.OPTIMUM, relaxedValues, incumbentValues, stats);
                    }
                    return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
                }
                if (nextRes.status != DualSimplexSolver.LpStatus.OPTIMAL) {
                    break;
                }
                pRoot = nextRes;
                rootCuts.addAll(newCuts);

                if (config.enableHeuristics) {
                    double[] rCand = PrimalHeuristics.tryRounding(pModel, originalModel, postMap, pRoot.primalValues, rootLb, rootUb, config);
                    if (rCand != null) {
                        tryUpdateIncumbent(rCand, true);
                        if (config.justTakeFeasible && incumbentValues != null) {
                            return new SolveOutcome(SolutionType.FEASIBLE, relaxedValues, incumbentValues, stats);
                        }
                    }
                }

                double delta = pRoot.objVal - prevObj;
                lastRoundStrong = delta >= 1e-4 * (1.0 + Math.abs(prevObj));
                if (rootCuts.size() >= softRootCutCap && !lastRoundStrong) {
                    break;
                }
                if (delta < 1e-6 * (1.0 + Math.abs(prevObj))) {
                    stallCount++;
                    if (stallCount >= 2) {
                        break;
                    }
                } else {
                    stallCount = 0;
                }
                prevObj = pRoot.objVal;
            }
        }

        stats.rootAfterCutsObj = originalModel.toOriginalObjective(pRoot.objVal);

        // Check if cut loop closed the gap (verify BEFORE snapping)
        double[] postCutOrig = postMap.unmapSolution(pRoot.primalValues);
        if (originalModel.verifyFeasibility(postCutOrig, config)) {
            tryUpdateIncumbent(postCutOrig, false);
        }

        // Root diving & feasibility pump heuristics
        if (config.enableHeuristics && pRoot.objVal < globalCutoff - 1e-9) {
            double[] diveCand = PrimalHeuristics.tryDiving(
                    rootSolver, pModel, originalModel, postMap,
                    pRoot.primalValues, rootLb, rootUb, pRoot.basis, config, stats);
            if (diveCand != null) {
                tryUpdateIncumbent(diveCand, true);
                if (config.justTakeFeasible && incumbentValues != null) {
                    return new SolveOutcome(SolutionType.FEASIBLE, relaxedValues, incumbentValues, stats);
                }
            }
            if (incumbentValues == null) {
                double[] fpCand = PrimalHeuristics.tryFeasibilityPump(pModel, originalModel, postMap, pRoot.primalValues, config);
                if (fpCand != null) {
                    tryUpdateIncumbent(fpCand, true);
                    if (config.justTakeFeasible && incumbentValues != null) {
                        return new SolveOutcome(SolutionType.FEASIBLE, relaxedValues, incumbentValues, stats);
                    }
                }
            }
        }

        if (pRoot.objVal >= globalCutoff - 1e-9) {
            stats.bestBound = stats.incumbentObj;
            SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
            return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
        }

        if (stats.lpSolves.get() >= config.maxSimplexes) {
            return new SolveOutcome(SolutionType.MAX_NUM_SIMPLEX, relaxedValues, incumbentValues, stats);
        }

        // 5. Build treeModel incorporating globally valid root cuts
        this.treeModel = buildTreeModelWithRootCuts(pModel, rootCuts);
        this.treeModel.ensureLocksComputed();
        this.propColRows = this.treeModel.getColRowsForPropagation(pModel.numRows, 64);
        this.pseudoCosts = new PseudoCostTable(treeModel.numVars);

        // Root binary probing: discover global fixings, tightened bounds, and deeper conflict-graph edges
        if (config.enableRootProbing && treeModel.numRows > 0 && treeModel.hasIntegerOrBinaryVars()) {
            if (!runRootBinaryProbing(pRoot.primalValues, rootLb, rootUb)) {
                if (incumbentValues != null) {
                    stats.bestBound = stats.incumbentObj;
                    return new SolveOutcome(SolutionType.OPTIMUM, relaxedValues, incumbentValues, stats);
                }
                return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
            }
        }

        // Create initial branch children from root LP solution (re-syncing LP if probing tightened bounds)
        DualSimplexSolver treeRootSolver = new DualSimplexSolver(treeModel, config);
        BasisSnapshot rootSnap = (rootCuts.isEmpty() || (pRoot.basis != null && pRoot.basis.numRows == treeModel.numRows))
                ? pRoot.basis
                : null;
        if (rootSnap != null) {
            DualSimplexSolver.LpResult reRoot = treeRootSolver.warmStartSolve(rootSnap, rootLb, rootUb, config.maxLpIterations, false);
            if (reRoot.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                if (incumbentValues != null) {
                    stats.bestBound = stats.incumbentObj;
                    return new SolveOutcome(SolutionType.OPTIMUM, relaxedValues, incumbentValues, stats);
                }
                return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
            }
            if (reRoot.status == DualSimplexSolver.LpStatus.OPTIMAL && reRoot.primalValues != null) {
                pRoot = reRoot;
                rootSnap = reRoot.basis;
                if (pRoot.objVal >= globalCutoff - 1e-9 && incumbentValues != null) {
                    stats.bestBound = stats.incumbentObj;
                    SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
                    return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
                }
            }
        }

        BranchingStrategy.BranchDecision rootDec = BranchingStrategy.selectBranch(
                treeModel, (rootSnap != null ? treeRootSolver : null), pseudoCosts,
                pRoot.primalValues, rootLb, rootUb, pRoot.objVal, globalCutoff, 0, config, stats);

        if (rootDec == null) {
            double[] orig = postMap.unmapSolution(pRoot.primalValues);
            if ((originalModel.verifyFeasibility(orig, config) && tryUpdateIncumbent(orig, false))
                    || tryPolishAndUpdateIncumbent(orig)) {
                stats.bestBound = stats.incumbentObj;
                return new SolveOutcome(config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM,
                        relaxedValues, incumbentValues, stats);
            }
            return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
        }

        if (rootDec.action == BranchingStrategy.Action.PRUNE_NODE) {
            if (incumbentValues != null) {
                stats.bestBound = stats.incumbentObj;
                return new SolveOutcome(SolutionType.OPTIMUM, relaxedValues, incumbentValues, stats);
            }
            return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
        }

        if (rootDec.action == BranchingStrategy.Action.RESOLVE_TIGHTENED) {
            SearchNode.BoundDelta rootTight = new SearchNode.BoundDelta(null, rootDec.varIdx, rootDec.downBound, rootDec.upBound);
            SearchNode tightenedRoot = new SearchNode(rootTight, rootSnap, pRoot.objVal, pRoot.objVal, 0, -1, false, 0.0);
            queue.push(tightenedRoot);
        } else {
            pushDecisionChildren(rootDec, null, rootLb, rootUb, rootSnap, pRoot.objVal, 0);
        }

        // 6. Execute Branch-and-Cut search (single-threaded or parallel worker pool)
        if (config.numThreads <= 1) {
            runWorkerLoop(true);
        } 
        else {
            int workers = Math.min(config.numThreads, 64);
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            CountDownLatch latch = new CountDownLatch(workers);
            try {
                for (int w = 0; w < workers; w++) {
                    pool.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                runWorkerLoop(false);
                            } catch (Throwable t) {
                                workerFailure.compareAndSet(null, t);
                                workerError.set(true);
                                if (t instanceof OutOfMemoryError) {
                                    queue.clearOnAbort();
                                } else {
                                    queue.requestStop();
                                }
                            } finally {
                                latch.countDown();
                            }
                        }
                    });
                }
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workerFailure.compareAndSet(null, new RuntimeException("Branch-and-Cut interrupted", e));
                workerError.set(true);
                queue.requestStop();
            } finally {
                pool.shutdownNow();
            }
        }

        Throwable err = workerFailure.get();
        if (err != null) {
            if (err instanceof Error) {
                throw (Error) err;
            }
            if (err instanceof RuntimeException) {
                throw (RuntimeException) err;
            }
            throw new RuntimeException("Worker failure in Branch-and-Cut", err);
        }

        if (hitMaxSimplex.get()) {
            return new SolveOutcome(SolutionType.MAX_NUM_SIMPLEX, relaxedValues, incumbentValues, stats);
        }
        double unresolvedBnd = minUnresolvedBound;
        if (unresolvedBnd < Double.POSITIVE_INFINITY) {
            boolean prunedByIncumbent = (incumbentValues != null) && (unresolvedBnd >= globalCutoff - 1e-9);
            if (!prunedByIncumbent) {
                if (config.justTakeFeasible && incumbentValues != null) {
                    return new SolveOutcome(SolutionType.FEASIBLE, relaxedValues, incumbentValues, stats);
                }
                throw new IllegalStateException(
                        "Unrecoverable numerical error in Branch-and-Cut LP relaxation (unresolvedBound="
                                + unresolvedBnd + ", cutoff=" + globalCutoff + ")");
            }
        }
        if (incumbentValues != null) {
            stats.bestBound = stats.incumbentObj;
            SolutionType st = config.justTakeFeasible ? SolutionType.FEASIBLE : SolutionType.OPTIMUM;
            return new SolveOutcome(st, relaxedValues, incumbentValues, stats);
        }
        return new SolveOutcome(SolutionType.VUOTUM, relaxedValues, null, stats);
    }

    private void runWorkerLoop(boolean singleThread) {
        DualSimplexSolver solver = new DualSimplexSolver(treeModel, config);
        CutManager cutMgr = (config.enableCuts && treeModel.numRows > 0 && treeModel.hasIntegerOrBinaryVars())
                ? new CutManager(treeModel, config, conflictGraph, vubMap, stats)
                : null;
        int baseTreeRows = solver.getBaseNumRows();
        int n = treeModel.numVars;
        double[] workLb = new double[n];
        double[] workUb = new double[n];
        NodePropagator propagator = new NodePropagator(treeModel, propColRows, conflictGraph);
        BranchingStrategy.Scratch branchScratch = new BranchingStrategy.Scratch(n);
        ArrayDeque<SearchNode> localDfsStack = new ArrayDeque<>();
        long localNodeCount = 0L;

        // Level B thread-local adaptation state (zero lock contention)
        final boolean adaptive = config.enableDynamicAdaptation;
        int effectiveMaxCutDepth = config.maxCutDepthTree;
        long treeCutSkipMask = 0L;
        long treeCutChecks = 0L;
        int treeCutAttempts = 0;
        double treeCutEffEma = 0.25;
        int treeCutLowStreak = 0;

        long lastSeenIncVer = incumbentVersion.get();
        long roundingMaskNoInc = Math.max(0L, config.roundingInitialMaskNoInc);
        long roundingMaskWithInc = Math.max(0L, config.roundingInitialMaskWithInc);
        int roundingMisses = 0;

        while (!queue.isStopRequested()) {
            SearchNode current = queue.popOrWait();
            if (current == null) {
                break;
            }
            try {
                // Local plunging & memory-saving DFS loop (preserves hot LU and bounds heap memory)
                int plungeDepth = 0;
                boolean hotLuAvailable = false;

                while ((current != null || !localDfsStack.isEmpty()) && !queue.isStopRequested()) {
                    if (current == null) {
                        current = localDfsStack.pop();
                        plungeDepth = 0;
                        hotLuAvailable = false;
                    }
                    if (stats.lpSolves.get() >= config.maxSimplexes) {
                        hitMaxSimplex.set(true);
                        queue.requestStop();
                        break;
                    }
                    if (current.parentBound >= globalCutoff - 1e-9) {
                        stats.nodesPrunedByBound.incrementAndGet();
                        current = null;
                        continue;
                    }

                    // Truncate any tree-local cuts before solving next node
                    if (solver.getNumRows() > baseTreeRows) {
                        solver.truncateCuts(baseTreeRows);
                        hotLuAvailable = false;
                    }

                    // Materialize node bounds from compact delta chain into reusable worker buffers
                    current.materializeBounds(treeModel.lb, treeModel.ub, workLb, workUb);
                    SearchNode.BoundDelta currentBounds = current.bounds;

                    // Fast incremental local FBBT / VUB / ConflictGraph propagation BEFORE solving LP
                    if (currentBounds != null) {
                        if (!propagator.propagateSingle(currentBounds.varIdx, workLb, workUb, currentBounds)) {
                            stats.nodesPrunedByInfeasibility.incrementAndGet();
                            current = null;
                            continue;
                        }
                        currentBounds = propagator.getResultBounds();
                    }

                    int warmIterCap = Math.min(config.maxLpIterations, Math.max(5_000, 10 * solver.getNumRows()));
                    long tLp = System.nanoTime();
                    DualSimplexSolver.LpResult res = solver.warmStartSolve(
                            current.basis, workLb, workUb, warmIterCap, hotLuAvailable);
                    stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
                    stats.lpSolves.incrementAndGet();
                    stats.simplexIterations.addAndGet(res.iterations);
                    stats.nodesExplored.incrementAndGet();
                    localNodeCount++;

                    // Retry once from a clean all-logical basis if warm-start hit numerical trouble or Bland stall
                    if (res.status != DualSimplexSolver.LpStatus.OPTIMAL
                            && res.status != DualSimplexSolver.LpStatus.INFEASIBLE
                            && (current.basis != null || hotLuAvailable)) {
                        int coldIterCap = Math.min(config.maxLpIterations, Math.max(10_000, 20 * solver.getNumRows()));
                        tLp = System.nanoTime();
                        res = solver.warmStartSolve(null, workLb, workUb, coldIterCap, false);
                        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
                        stats.lpSolves.incrementAndGet();
                        stats.simplexIterations.addAndGet(res.iterations);
                        hotLuAvailable = false;
                    }

                    // If still non-optimal (e.g. dual numerical error or spurious unboundedness), recover via LpSolver
                    if (res.status != DualSimplexSolver.LpStatus.OPTIMAL
                            && res.status != DualSimplexSolver.LpStatus.INFEASIBLE) {
                        res = solveModelLpFallback(treeModel, workLb, workUb, current.parentBound);
                        hotLuAvailable = false;
                    }

                    if (res.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                        stats.nodesPrunedByInfeasibility.incrementAndGet();
                        current = null;
                        continue;
                    }
                    if (res.status != DualSimplexSolver.LpStatus.OPTIMAL) {
                        recordUnresolvedNode(current.parentBound);
                        current = null;
                        continue;
                    }

                    // Record pseudo-cost observation from parent->child
                    if (current.branchVar >= 0) {
                        double deg = res.objVal - current.parentBound;
                        pseudoCosts.record(current.branchVar, current.branchUp, current.branchFrac, deg);
                    }

                    if (res.objVal >= globalCutoff - 1e-9) {
                        stats.nodesPrunedByBound.incrementAndGet();
                        current = null;
                        continue;
                    }

                    // Optional shallow-depth tree cuts (with Level B EMA adaptation when enabled)
                    if (cutMgr != null && res.basis != null && config.maxCutRoundsTree > 0) {
                        boolean tryTreeCuts = adaptive
                                ? (current.depth <= effectiveMaxCutDepth && ((treeCutChecks++ & treeCutSkipMask) == 0L))
                                : (current.depth <= config.maxCutDepthTree);
                        if (tryTreeCuts) {
                            double objBeforeCuts = res.objVal;
                            boolean prunedByCuts = false;
                            boolean cutEffective = false;
                            for (int cr = 0; cr < config.maxCutRoundsTree; cr++) {
                                double prevRoundObj = res.objVal;
                                List<Cut> nodeCuts = cutMgr.separate(solver, res.primalValues, workLb, workUb, false);
                                if (nodeCuts.isEmpty()) {
                                    break;
                                }
                                tLp = System.nanoTime();
                                DualSimplexSolver.LpResult cutRes = solver.addCutsAndReoptimize(nodeCuts, config.maxLpIterations);
                                stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
                                stats.lpSolves.incrementAndGet();
                                stats.simplexIterations.addAndGet(cutRes.iterations);

                                if (cutRes.status == DualSimplexSolver.LpStatus.INFEASIBLE) {
                                    stats.nodesPrunedByInfeasibility.incrementAndGet();
                                    prunedByCuts = true;
                                    cutEffective = true;
                                    break;
                                }
                                if (cutRes.status != DualSimplexSolver.LpStatus.OPTIMAL) {
                                    break;
                                }
                                res = cutRes;
                                if (res.objVal >= globalCutoff - 1e-9) {
                                    stats.nodesPrunedByBound.incrementAndGet();
                                    prunedByCuts = true;
                                    cutEffective = true;
                                    break;
                                }
                                if ((res.objVal - prevRoundObj) < 1e-5 * (1.0 + Math.abs(prevRoundObj))) {
                                    break;
                                }
                            }
                            if (adaptive) {
                                if (!cutEffective && (res.objVal - objBeforeCuts) >= 1e-4 * (1.0 + Math.abs(objBeforeCuts))) {
                                    cutEffective = true;
                                }
                                treeCutAttempts++;
                                treeCutEffEma = 0.8 * treeCutEffEma + 0.2 * (cutEffective ? 1.0 : 0.0);
                                if (treeCutAttempts >= 16 && (treeCutAttempts & 7) == 0) {
                                    if (treeCutEffEma < 0.05) {
                                        treeCutLowStreak++;
                                        if (effectiveMaxCutDepth > 1) {
                                            effectiveMaxCutDepth--;
                                        }
                                        long capMask = (treeCutLowStreak >= 3) ? 31L : 15L;
                                        treeCutSkipMask = Math.min(capMask, (treeCutSkipMask << 1) | 1L);
                                    } else if (treeCutEffEma > 0.35) {
                                        treeCutLowStreak = 0;
                                        treeCutSkipMask = 0L;
                                        int maxExtDepth = Math.min(config.maxCutDepthTree + 2, 10);
                                        if (config.maxCutDepthTree > 0 && effectiveMaxCutDepth < maxExtDepth) {
                                            effectiveMaxCutDepth++;
                                        }
                                    }
                                }
                            }
                            if (prunedByCuts) {
                                current = null;
                                continue;
                            }
                        }
                    }

                    // Fast discrete feasibility check BEFORE unmapping & scanning all original rows
                    double[] origCand = null;
                    if (!treeModel.sosConstraints.isEmpty() || treeModel.isDiscreteFeasible(res.primalValues, config)) {
                        origCand = postMap.unmapSolution(res.primalValues);
                        if (originalModel.verifyFeasibility(origCand, config) && tryUpdateIncumbent(origCand, false)) {
                            current = null;
                            continue;
                        }
                    }

                    // Throttled rounding heuristic at node (Level B adaptive backoff + reset on new incumbent)
                    boolean hasInc = (incumbentValues != null);
                    boolean runRounding;
                    if (!adaptive) {
                        runRounding = config.enableHeuristics && (
                                (!hasInc && (current.depth <= 12 || (localNodeCount & 3L) == 0L))
                                || (hasInc && (current.depth <= 6 || (localNodeCount & 7L) == 0L))
                        );
                    } else {
                        long curIncVer = incumbentVersion.get();
                        if (curIncVer != lastSeenIncVer) {
                            lastSeenIncVer = curIncVer;
                            roundingMisses = 0;
                            roundingMaskWithInc = Math.max(0L, config.roundingInitialMaskWithInc);
                        }
                        if (config.enableHeuristics) {
                            long mask = hasInc ? roundingMaskWithInc : roundingMaskNoInc;
                            int fastDepth = hasInc ? 4 : 8;
                            runRounding = (current.depth <= fastDepth)
                                    || ((localNodeCount & mask) == 0L);
                        } else {
                            runRounding = false;
                        }
                    }
                    if (runRounding) {
                        long verBefore = incumbentVersion.get();
                        double[] rCand = PrimalHeuristics.tryRounding(
                                treeModel, originalModel, postMap, res.primalValues, workLb, workUb, config);
                        boolean improved = false;
                        if (rCand != null) {
                            tryUpdateIncumbent(rCand, true);
                            improved = (incumbentVersion.get() > verBefore);
                            if (res.objVal >= globalCutoff - 1e-9 || queue.isStopRequested()) {
                                current = null;
                                continue;
                            }
                        }
                        if (adaptive) {
                            if (improved) {
                                roundingMisses = 0;
                                if (hasInc) {
                                    roundingMaskWithInc = Math.max(1L, roundingMaskWithInc >> 1);
                                } else {
                                    roundingMaskNoInc = Math.max(1L, roundingMaskNoInc >> 1);
                                }
                            } else {
                                roundingMisses++;
                                int missThresh = hasInc ? 16 : 24;
                                if (roundingMisses >= missThresh) {
                                    roundingMisses = 0;
                                    if (hasInc) {
                                        roundingMaskWithInc = Math.min(63L, (roundingMaskWithInc << 1) | 1L);
                                    } else {
                                        roundingMaskNoInc = Math.min(63L, (roundingMaskNoInc << 1) | 1L);
                                    }
                                }
                            }
                        }
                    }

                    // Occasional RINS primal improvement heuristic (at most 1 thread at a time, profile-scaled backoff)
                    if (config.enableHeuristics && config.enableRins && incumbentValues != null
                            && res.objVal < globalCutoff - 1e-4) {
                        long explored = stats.nodesExplored.get();
                        long target = nextRinsNode.get();
                        long backoff = Math.max(2L, config.rinsBackoffFactor);
                        long nextTarget = (target > Long.MAX_VALUE / backoff) ? Long.MAX_VALUE : target * backoff;
                        if (explored >= target && nextRinsNode.compareAndSet(target, nextTarget)) {
                            if (rinsRunning.compareAndSet(false, true)) {
                                try {
                                    double[] incSnap = incumbentValues;
                                    double[] rinsCand = PrimalHeuristics.tryRins(
                                            treeModel, originalModel, postMap, res.primalValues, incSnap, config);
                                    if (rinsCand != null) {
                                        tryUpdateIncumbent(rinsCand, true);
                                        if (res.objVal >= globalCutoff - 1e-9 || queue.isStopRequested()) {
                                            current = null;
                                            continue;
                                        }
                                    }
                                } finally {
                                    rinsRunning.set(false);
                                }
                            }
                        }
                    }

                    // Reduced-cost variable fixing (when incumbent exists and LP basis/duals are exact)
                    if (incumbentValues != null && res.basis != null && res.reducedCosts != null) {
                        int rcFixed = propagator.applyReducedCostFixing(
                                res.objVal, globalCutoff, res.reducedCosts, res.basis.varStatus,
                                workLb, workUb, currentBounds);
                        if (rcFixed > 0) {
                            currentBounds = propagator.getResultBounds();
                            if (!propagator.propagate(propagator.getSeedBuffer(), rcFixed, workLb, workUb, currentBounds)) {
                                stats.nodesPrunedByInfeasibility.incrementAndGet();
                                current = null;
                                continue;
                            }
                            currentBounds = propagator.getResultBounds();
                            // If propagation tightened a bound that cuts off the current LP point, re-solve LP
                            boolean lpViolated = false;
                            for (int j = 0; j < n; j++) {
                                double xv = res.primalValues[j];
                                if (xv < workLb[j] - 1e-6 || xv > workUb[j] + 1e-6) {
                                    lpViolated = true;
                                    break;
                                }
                            }
                            if (lpViolated) {
                                current = new SearchNode(currentBounds, res.basis, res.objVal, res.objVal,
                                        current.depth, -1, false, 0.0);
                                hotLuAvailable = (res.basis != null && solver.getNumRows() == baseTreeRows);
                                continue;
                            }
                        }
                    }

                    // Branching decision
                    BranchingStrategy.BranchDecision dec = BranchingStrategy.selectBranch(
                            treeModel, (res.basis != null ? solver : null), pseudoCosts,
                            res.primalValues, workLb, workUb, res.objVal,
                            globalCutoff, current.depth, config, stats, branchScratch);

                    if (dec == null) {
                        // All integer/SOS/semicont conditions satisfied in treeModel; verify/polish in originalModel
                        if (origCand == null) {
                            origCand = postMap.unmapSolution(res.primalValues);
                        }
                        if (!(originalModel.verifyFeasibility(origCand, config) && tryUpdateIncumbent(origCand, false))) {
                            tryPolishAndUpdateIncumbent(origCand);
                        }
                        current = null;
                        continue;
                    }
                    if (dec.action == BranchingStrategy.Action.PRUNE_NODE) {
                        stats.nodesPrunedByBound.incrementAndGet();
                        current = null;
                        continue;
                    }
                    if (dec.action == BranchingStrategy.Action.RESOLVE_TIGHTENED) {
                        SearchNode.BoundDelta tightDelta = new SearchNode.BoundDelta(
                                currentBounds, dec.varIdx, dec.downBound, dec.upBound);
                        current = new SearchNode(tightDelta, res.basis, res.objVal, res.objVal,
                                current.depth, -1, false, 0.0);
                        hotLuAvailable = (res.basis != null);
                        continue;
                    }

                    // Build two children; in memory-saving mode switch to thread-local DFS to cap open nodes
                    boolean memSave = queue.isMemorySavingMode();
                    // Always preserve BasisSnapshot for warm-start unless JVM heap is actually under pressure
                    BasisSnapshot queuedSnap = queue.shouldDropBasis() ? null : res.basis;
                    SearchNode[] children = buildChildren(
                            dec, currentBounds, workLb, workUb,
                            res.basis, queuedSnap, res.objVal, current.depth);
                    SearchNode primaryChild = children[0];
                    SearchNode secondaryChild = children[1];

                    if (memSave) {
                        if (secondaryChild != null) {
                            localDfsStack.push(secondaryChild);
                        }
                        if (primaryChild != null) {
                            current = primaryChild;
                            plungeDepth++;
                            hotLuAvailable = (res.basis != null && solver.getNumRows() == baseTreeRows);
                        } else {
                            current = null;
                        }
                    } else {
                        if (secondaryChild != null) {
                            queue.push(secondaryChild);
                        }
                        if (!localDfsStack.isEmpty() && queue.getLiveNodes() < 4096) {
                            queue.push(localDfsStack.pollLast());
                        }
                        if (primaryChild != null && plungeDepth < config.maxPlungeDepth) {
                            current = primaryChild;
                            plungeDepth++;
                            hotLuAvailable = (res.basis != null && solver.getNumRows() == baseTreeRows);
                        } else {
                            if (primaryChild != null) {
                                queue.push(primaryChild);
                            }
                            current = null;
                        }
                    }
                }
            } finally {
                localDfsStack.clear();
                queue.markWorkerFinished();
            }
        }
    }

    private void pushDecisionChildren(BranchingStrategy.BranchDecision dec,
            SearchNode.BoundDelta parentDelta,
            double[] lb, double[] ub, BasisSnapshot snap, double parentObj, int depth) {
        SearchNode[] children = buildChildren(dec, parentDelta, lb, ub, snap, snap, parentObj, depth);
        if (children[0] != null) queue.push(children[0]);
        if (children[1] != null) queue.push(children[1]);
    }

    /**
     * Returns [preferredPlungeChild, secondaryQueueChild].
     */
    private SearchNode[] buildChildren(BranchingStrategy.BranchDecision dec,
            SearchNode.BoundDelta parentDelta,
            double[] lb, double[] ub,
            BasisSnapshot primarySnap, BasisSnapshot secondarySnap,
            double parentObj, int depth) {
        SearchNode c1 = null;
        SearchNode c2 = null;

        if (dec.action == BranchingStrategy.Action.BRANCH_INTEGER) {
            int j = dec.varIdx;
            double v = dec.varVal;
            double fDown = v - dec.downBound;
            double fUp = dec.upBound - v;
            BasisSnapshot snapDown = dec.preferUpFirst ? secondarySnap : primarySnap;
            BasisSnapshot snapUp = dec.preferUpFirst ? primarySnap : secondarySnap;

            if (lb[j] <= dec.downBound + config.primalTol) {
                SearchNode.BoundDelta dDelta = new SearchNode.BoundDelta(parentDelta, j, lb[j], dec.downBound);
                c1 = new SearchNode(dDelta, snapDown, parentObj, dec.downEstimate, depth + 1, j, false, fDown);
            }
            if (ub[j] >= dec.upBound - config.primalTol) {
                SearchNode.BoundDelta uDelta = new SearchNode.BoundDelta(parentDelta, j, dec.upBound, ub[j]);
                c2 = new SearchNode(uDelta, snapUp, parentObj, dec.upEstimate, depth + 1, j, true, fUp);
            }
            if (dec.preferUpFirst) {
                return new SearchNode[] { c2, c1 };
            }
            return new SearchNode[] { c1, c2 };
        }

        if (dec.action == BranchingStrategy.Action.BRANCH_SEMICONT) {
            int j = dec.varIdx;
            if (lb[j] <= 0.0 + config.primalTol && ub[j] >= 0.0 - config.primalTol) {
                SearchNode.BoundDelta zDelta = new SearchNode.BoundDelta(
                        parentDelta, j, Math.max(lb[j], 0.0), Math.min(ub[j], 0.0));
                c1 = new SearchNode(zDelta, primarySnap, parentObj, parentObj, depth + 1, -1, false, 0.0);
            }
            if (ub[j] >= dec.upBound - config.primalTol) {
                SearchNode.BoundDelta iDelta = new SearchNode.BoundDelta(
                        parentDelta, j, Math.max(lb[j], dec.upBound), ub[j]);
                c2 = new SearchNode(iDelta, secondarySnap, parentObj, parentObj, depth + 1, -1, false, 0.0);
            }
            return new SearchNode[] { c1, c2 };
        }

        if (dec.action == BranchingStrategy.Action.BRANCH_SOS) {
            if (dec.sosLeftFixZero != null) {
                SearchNode.BoundDelta lDelta = parentDelta;
                boolean ok = true;
                for (int idx : dec.sosLeftFixZero) {
                    if (lb[idx] > config.primalTol || ub[idx] < -config.primalTol) {
                        ok = false;
                        break;
                    }
                    lDelta = new SearchNode.BoundDelta(
                            lDelta, idx, Math.max(lb[idx], 0.0), Math.min(ub[idx], 0.0));
                }
                if (ok) {
                    c1 = new SearchNode(lDelta, primarySnap, parentObj, parentObj, depth + 1, -1, false, 0.0);
                }
            }
            if (dec.sosRightFixZero != null) {
                SearchNode.BoundDelta rDelta = parentDelta;
                boolean ok = true;
                for (int idx : dec.sosRightFixZero) {
                    if (lb[idx] > config.primalTol || ub[idx] < -config.primalTol) {
                        ok = false;
                        break;
                    }
                    rDelta = new SearchNode.BoundDelta(
                            rDelta, idx, Math.max(lb[idx], 0.0), Math.min(ub[idx], 0.0));
                }
                if (ok) {
                    c2 = new SearchNode(rDelta, secondarySnap, parentObj, parentObj, depth + 1, -1, false, 0.0);
                }
            }
            return new SearchNode[] { c1, c2 };
        }

        return new SearchNode[] { null, null };
    }

    /**
     * Resolves ambiguous non-optimal LP outcomes (NUMERICAL_ERROR / UNBOUNDED) at a B&C node
     * by checking pure primal feasibility with zero objective on the node's bounds.
     */
    private DualSimplexSolver.LpResult solveModelLpFallback(
            MipModel baseModel, double[] lb, double[] ub, double parentBound) {
        int n = baseModel.numVars;
        // Build continuous LP relaxation and solve with LpSolver (continuous FBBT + Ruiz equilibration scaling)
        byte[] allCont = new byte[n];
        boolean[] noSemi = new boolean[n];
        double[] zeroArr = new double[n];
        MipModel localContModel = new MipModel(
                n, baseModel.numRows, baseModel.maximize, baseModel.obj, baseModel.objOffset,
                Arrays.copyOf(lb, n), Arrays.copyOf(ub, n), allCont,
                noSemi, zeroArr, zeroArr,
                baseModel.varNames, baseModel.rowColIdx, baseModel.rowVal,
                baseModel.rowLhs, baseModel.rowRhs, java.util.Collections.<MipModel.SosConstraint>emptyList());

        long tLp = System.nanoTime();
        LpSolver scaledLp = new LpSolver(localContModel, config);
        LpSolver.LpOutcome out = scaledLp.solve();
        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
        stats.lpSolves.incrementAndGet();
        stats.simplexIterations.addAndGet(out.iterations);

        // Genuine LP infeasibility (either continuous presolve or Ruiz-scaled dual simplex with maxError == 0.0)
        if (out.status == SolutionType.VUOTUM && !Double.isInfinite(out.maxError)) {
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, out.iterations);
        }
        if (out.status == SolutionType.ILLIMITATUM) {
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.UNBOUNDED, Double.NEGATIVE_INFINITY, null, null, out.iterations);
        }
        if (out.status == SolutionType.MAX_ITERATIUM) {
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.ITERATION_LIMIT, Double.NaN, null, null, out.iterations);
        }
        if ((out.status == SolutionType.OPTIMUM || out.status == SolutionType.FEASIBLE)
                && out.solutionValues != null && !Double.isInfinite(out.maxError)) {
            double origSenseObj = localContModel.evaluateOriginalObjective(out.solutionValues);
            double internalObj = localContModel.toInternalObjective(origSenseObj);
            double validBound = Math.max(parentBound, internalObj - 1e-7 * (1.0 + Math.abs(internalObj)));
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.OPTIMAL,
                    validBound,
                    out.solutionValues,
                    null,
                    out.iterations);
        }
        // Fallback 2: pure primal feasibility check with zero objective (c = 0, no Dual Phase 1)
        tLp = System.nanoTime();
        SolverConfig feasCfg = config.withJustTakeFeasible(true);
        LpSolver.LpOutcome feasOut = new LpSolver(localContModel, feasCfg).solve();
        stats.lpTimeNanos.addAndGet(System.nanoTime() - tLp);
        stats.lpSolves.incrementAndGet();
        stats.simplexIterations.addAndGet(feasOut.iterations);

        int totalIters = out.iterations + feasOut.iterations;
        if (feasOut.status == SolutionType.VUOTUM && !Double.isInfinite(feasOut.maxError)) {
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.INFEASIBLE, Double.POSITIVE_INFINITY, null, null, totalIters);
        }
        if (parentBound > Double.NEGATIVE_INFINITY
                && (feasOut.status == SolutionType.FEASIBLE || feasOut.status == SolutionType.OPTIMUM)
                && feasOut.solutionValues != null && !Double.isInfinite(feasOut.maxError)) {
            return new DualSimplexSolver.LpResult(
                    DualSimplexSolver.LpStatus.OPTIMAL,
                    parentBound,
                    feasOut.solutionValues,
                    null,
                    totalIters);
        }
        return new DualSimplexSolver.LpResult(
                DualSimplexSolver.LpStatus.NUMERICAL_ERROR, Double.NaN, null, null, totalIters);
    }

    private void recordUnresolvedNode(double parentBound) {
        synchronized (unresolvedLock) {
            if (parentBound < minUnresolvedBound) {
                minUnresolvedBound = parentBound;
            }
        }
    }

    /**
     * Lightweight root binary probing using NodePropagator:
     * Tests x_j = 0 and x_j = 1 on up to 80 unfixed binary variables (fractional first) to detect:
     * - global fixings (if one branch is infeasible),
     * - global bound tightenings (intersection of both feasible branches),
     * - indirect conflict-graph edges between binary literals.
     * Returns false if the problem is proven globally infeasible.
     */
    private boolean runRootBinaryProbing(double[] xRoot, double[] rootLb, double[] rootUb) {
        int n = treeModel.numVars;
        int[] candidates = new int[Math.min(80, n)];
        int candCount = 0;

        // Pass 1: fractional binary vars first; Pass 2: remaining unfixed binary vars
        for (int pass = 0; pass < 2 && candCount < candidates.length; pass++) {
            for (int j = 0; j < n && candCount < candidates.length; j++) {
                if (treeModel.varType[j] != MipModel.VAR_BINARY || treeModel.isSemicont[j]) {
                    continue;
                }
                if (rootUb[j] - rootLb[j] <= 0.5 || propColRows[j].length == 0) {
                    continue;
                }
                boolean isFrac = (xRoot != null && j < xRoot.length && xRoot[j] > 0.01 && xRoot[j] < 0.99);
                if ((pass == 0) != isFrac) {
                    continue;
                }
                candidates[candCount++] = j;
            }
        }
        if (candCount == 0) {
            return true;
        }

        NodePropagator prop = new NodePropagator(treeModel, propColRows, conflictGraph);
        double[] lb0 = new double[n];
        double[] ub0 = new double[n];
        double[] lb1 = new double[n];
        double[] ub1 = new double[n];

        for (int c = 0; c < candCount; c++) {
            int j = candidates[c];
            if (rootUb[j] - rootLb[j] <= 0.5) {
                continue;
            }

            // Probe x_j = 0
            System.arraycopy(rootLb, 0, lb0, 0, n);
            System.arraycopy(rootUb, 0, ub0, 0, n);
            ub0[j] = 0.0;
            boolean ok0 = prop.propagateSingle(j, lb0, ub0, null);

            // Probe x_j = 1
            System.arraycopy(rootLb, 0, lb1, 0, n);
            System.arraycopy(rootUb, 0, ub1, 0, n);
            lb1[j] = 1.0;
            boolean ok1 = prop.propagateSingle(j, lb1, ub1, null);

            if (!ok0 && !ok1) {
                return false; // globally infeasible!
            }
            if (!ok0) {
                // Must have x_j = 1 globally
                rootLb[j] = 1.0;
                treeModel.lb[j] = 1.0;
                if (!prop.propagateSingle(j, rootLb, rootUb, null)) {
                    return false;
                }
                System.arraycopy(rootLb, 0, treeModel.lb, 0, n);
                System.arraycopy(rootUb, 0, treeModel.ub, 0, n);
                continue;
            }
            if (!ok1) {
                // Must have x_j = 0 globally
                rootUb[j] = 0.0;
                treeModel.ub[j] = 0.0;
                if (!prop.propagateSingle(j, rootLb, rootUb, null)) {
                    return false;
                }
                System.arraycopy(rootLb, 0, treeModel.lb, 0, n);
                System.arraycopy(rootUb, 0, treeModel.ub, 0, n);
                continue;
            }

            // Both branches feasible: extract implied conflicts & common bound tightenings
            for (int k = 0; k < n; k++) {
                if (k == j) {
                    continue;
                }
                // Common global bound tightening across both branches
                double commonLb = Math.min(lb0[k], lb1[k]);
                if (commonLb > rootLb[k] + 1e-6 * (1.0 + Math.abs(rootLb[k]))) {
                    rootLb[k] = Math.min(rootUb[k], commonLb);
                    treeModel.lb[k] = rootLb[k];
                }
                double commonUb = Math.max(ub0[k], ub1[k]);
                if (commonUb < rootUb[k] - 1e-6 * (1.0 + Math.abs(rootUb[k]))) {
                    rootUb[k] = Math.max(rootLb[k], commonUb);
                    treeModel.ub[k] = rootUb[k];
                }
                // Record newly discovered binary implications in conflictGraph
                if (conflictGraph != null && treeModel.varType[k] == MipModel.VAR_BINARY && rootUb[k] - rootLb[k] > 0.5) {
                    if (ub0[k] <= 1e-6) {
                        conflictGraph.addConflict(2 * j + 1, 2 * k); // (x_j=0) => (x_k=0), conflicts with (x_k=1)
                    } else if (lb0[k] >= 1.0 - 1e-6) {
                        conflictGraph.addConflict(2 * j + 1, 2 * k + 1); // (x_j=0) => (x_k=1), conflicts with (x_k=0)
                    }
                    if (ub1[k] <= 1e-6) {
                        conflictGraph.addConflict(2 * j, 2 * k); // (x_j=1) => (x_k=0), conflicts with (x_k=1)
                    } else if (lb1[k] >= 1.0 - 1e-6) {
                        conflictGraph.addConflict(2 * j, 2 * k + 1); // (x_j=1) => (x_k=1), conflicts with (x_k=0)
                    }
                }
            }
        }
        return true;
    }

    private synchronized boolean tryPolishAndUpdateIncumbent(double[] origX) {
        if (origX == null) {
            return false;
        }
        for (int j = 0; j < originalModel.numVars; j++) {
            if (originalModel.varType[j] != MipModel.VAR_CONTINUOUS) {
                if (Math.abs(origX[j] - Math.rint(origX[j])) > 1e-3) {
                    return false;
                }
            }
        }
        double[] candidate = polishFixedIntegerSolution(origX);
        if (candidate == null) {
            return false;
        }
        return tryUpdateIncumbent(candidate, false);
    }

    private synchronized boolean tryUpdateIncumbent(double[] origX, boolean fromHeuristic) {
        if (!originalModel.verifyFeasibility(origX, config)) {
            return false;
        }
        double[] candidate = polishFixedIntegerSolution(origX);
        if (candidate == null) {
            return false;
        }
        double origObj = originalModel.evaluateOriginalObjective(candidate);
        double intObj = originalModel.toInternalObjective(origObj);
        if (incumbentValues == null || intObj < incumbentInternalObj - 1e-11) {
            incumbentValues = Arrays.copyOf(candidate, candidate.length);
            incumbentInternalObj = intObj;
            incumbentVersion.incrementAndGet();
            stats.incumbentObj = origObj;
            if (fromHeuristic) {
                stats.heuristicSolutions.incrementAndGet();
            }
            double newCutoff = pureIntegerObjective
                    ? (Math.rint(intObj) - 1.0 + 1e-6)
                    : (intObj - 1e-9);
            if (newCutoff < globalCutoff) {
                globalCutoff = newCutoff;
            }
            queue.updateCutoff(globalCutoff);
            if (config.justTakeFeasible) {
                queue.requestStop();
            }
        }
        return true;
    }

    /**
     * Re-solves the original continuous LP with all integer/binary variables fixed
     * to their exact snapped values so continuous variables reach full machine precision.
     * Returns null if snapping (and polishing) yields an infeasible point.
     */
    private double[] polishFixedIntegerSolution(double[] origX) {
        boolean hasContinuous = false;
        for (int j = 0; j < originalModel.numVars; j++) {
            if (originalModel.varType[j] == MipModel.VAR_CONTINUOUS) {
                hasContinuous = true;
                break;
            }
        }
        int n = originalModel.numVars;
        if (!hasContinuous || polishSolver == null) {
            double[] snapped = Arrays.copyOf(origX, n);
            originalModel.snapIntegers(snapped);
            return originalModel.verifyFeasibility(snapped, config) ? snapped : null;
        }
        double[] pLb = new double[n];
        double[] pUb = new double[n];
        for (int j = 0; j < n; j++) {
            if (originalModel.varType[j] != MipModel.VAR_CONTINUOUS) {
                double iv = Math.rint(origX[j]);
                if (iv == -0.0) iv = 0.0;
                pLb[j] = iv;
                pUb[j] = iv;
            } else if (originalModel.isSemicont[j]) {
                if (Math.abs(origX[j]) <= config.feasCheckTol) {
                    pLb[j] = 0.0;
                    pUb[j] = 0.0;
                } else {
                    pLb[j] = Math.max(originalModel.lb[j], originalModel.semiLower[j]);
                    pUb[j] = originalModel.ub[j];
                }
            } else {
                pLb[j] = originalModel.lb[j];
                pUb[j] = originalModel.ub[j];
            }
        }
        if (!originalModel.sosConstraints.isEmpty()) {
            for (int g = 0; g < originalModel.sosConstraints.size(); g++) {
                MipModel.SosConstraint sos = originalModel.sosConstraints.get(g);
                for (int k = 0; k < sos.varIndices.length; k++) {
                    int v = sos.varIndices[k];
                    if (Math.abs(origX[v]) <= config.feasCheckTol) {
                        pLb[v] = 0.0;
                        pUb[v] = 0.0;
                    }
                }
            }
        }
        DualSimplexSolver.LpResult res = polishSolver.warmStartSolve(
                polishBaseSnap, pLb, pUb, config.maxLpIterations, false);
        if (res.status == DualSimplexSolver.LpStatus.OPTIMAL && res.primalValues != null) {
            double[] polished = Arrays.copyOf(res.primalValues, n);
            originalModel.snapIntegers(polished);
            if (originalModel.verifyFeasibility(polished, config)) {
                polishBaseSnap = res.basis;
                return polished;
            }
        }
        if (res.status != DualSimplexSolver.LpStatus.INFEASIBLE) {
            double[] snapped = Arrays.copyOf(origX, n);
            originalModel.snapIntegers(snapped);
            if (originalModel.verifyFeasibility(snapped, config)) {
                return snapped;
            }
        }
        return null;
    }

    private static MipModel buildTreeModelWithRootCuts(MipModel pModel, List<Cut> rootCuts) {
        if (rootCuts == null || rootCuts.isEmpty()) {
            return pModel;
        }
        int oldM = pModel.numRows;
        int newM = oldM + rootCuts.size();
        int[][] rCols = new int[newM][];
        double[][] rVals = new double[newM][];
        double[] rLhs = new double[newM];
        double[] rRhs = new double[newM];

        for (int i = 0; i < oldM; i++) {
            rCols[i] = pModel.rowColIdx[i];
            rVals[i] = pModel.rowVal[i];
            rLhs[i] = pModel.rowLhs[i];
            rRhs[i] = pModel.rowRhs[i];
        }
        for (int k = 0; k < rootCuts.size(); k++) {
            Cut c = rootCuts.get(k);
            rCols[oldM + k] = c.cols;
            rVals[oldM + k] = c.vals;
            rLhs[oldM + k] = Double.NEGATIVE_INFINITY;
            rRhs[oldM + k] = c.rhs;
        }
        return new MipModel(
                pModel.numVars, newM, pModel.maximize, pModel.obj, pModel.objOffset,
                pModel.lb, pModel.ub, pModel.varType,
                pModel.isSemicont, pModel.semiLower, pModel.semiUpper,
                pModel.varNames, rCols, rVals, rLhs, rRhs, pModel.sosConstraints);
    }
}
