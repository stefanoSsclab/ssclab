package org.ssclab.pl.milp;

import static org.ssclab.pl.milp.util.CsvSplitter.*;

import java.io.BufferedReader;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.ssclab.context.Context;
import org.ssclab.context.Session;
import org.ssclab.datasource.DataSource;
import org.ssclab.i18n.RB;
import org.ssclab.log.SscLevel;
import org.ssclab.log.SscLogger;
import org.ssclab.pl.milp.FormatTypeInput.FormatType;
import org.ssclab.pl.milp.ObjectiveFunction.TARGET_FO;
import org.ssclab.pl.milp.SosGroup.TYPE_SOS_GROUP;
import org.ssclab.pl.milp.Variable.TYPE_VAR;
import org.ssclab.pl.milp.scanjson.ScanConstraintFromJson;
import org.ssclab.pl.milp.scanjson.ScanSintaxJson;
import org.ssclab.pl.milp.scantext.CheckSintaxText;
import org.ssclab.pl.milp.scantext.ScanConstraintFromLine;
import org.ssclab.pl.milp.scantext.ScanFoFromLine;
import org.ssclab.pl.milp.scantext.ScanVarFromText;
import org.ssclab.pl.milp.simplex.SimplexException;
import org.ssclab.pl.milp.util.MILPThreadsNumber;
import org.ssclab.pl.milp2.BranchAndCutSolver;
import org.ssclab.pl.milp2.MipModel;
import org.ssclab.pl.milp2.ModelFeatures;
import org.ssclab.pl.milp2.SolverConfig;
import org.ssclab.pl.milp2.SolverStats;

import org.ssclab.ref.Input;

/**
 * Modern high-performance Mixed-Integer Linear Programming (MILP) solver based on
 * Revised Dual Simplex with warm-start and Sparse LU factorization, Presolve,
 * Multi-family Cutting Planes (GMI, MIR, Lifted Cover, Clique, Flow Cover),
 * Primal Heuristics (Rounding, Diving, Feasibility Pump, RINS),
 * Reliability Branching, and Parallel Branch-and-Cut.
 *
 * <p>By default, {@code MILP} runs with {@link StrategyProfile#AUTO} (zero-dependency
 * Bayesian profile selection after Presolve + Root LP) and online dynamic Branch-and-Cut
 * adaptation enabled ({@link #setDynamicAdaptation(boolean)}). Both can be customized
 * without ever altering numerical tolerances.</p>
 *
 * @see StrategyProfile
 */
public final class MILP {

    public static double NaN = Double.NaN;

    private static final Logger logger = SscLogger.getLogger();

    private final PLProblem originalProblem;
    private SolutionType typeSolution;
    private final Epsilons epsilons = new Epsilons();
    private int numMaxSimplex = 1_000_000_000;
    private int numMaxIteration = 10_000_000;
    private boolean isJustTakeFeasibleSolution;
    private StrategyProfile strategyProfile = StrategyProfile.AUTO;
    private boolean dynamicAdaptation = true;
    private boolean extractFeatures = false;
    private SolverStats lastStats;
    private MILPThreadsNumber threadNumber = MILPThreadsNumber.AUTO;
    private Integer customThreadCount = null;
    private final Meta meta = new Meta();
    private String title;

    private Solution relaxedSolution;
    private Solution optimalSolution;

    {
        logger.log(Level.INFO, "##############################################");
        logger.log(Level.INFO, RB.getString("it.ssc.context.Session_Impl.msg0"));
        logger.log(Level.INFO, "##############################################");
    }

    /**
     * Constructor of a MILP2 object for solving problems formulated in inequality text format.
     */
    public MILP(String pl_text) throws Exception {
        Objects.requireNonNull(pl_text, "pl_text must not be null");
        BufferedReader br = null;
        ScanConstraintFromLine scanConst;
        ArrayList<String> listVar;
        LinearObjectiveFunction fo;
        try {
            br = new BufferedReader(new StringReader(pl_text));
            br = splitterBounds(br);
            String lineFo = new CheckSintaxText(br).getLineFO();
            br.close();
            br = new BufferedReader(new StringReader(pl_text));
            br = splitterBoundsAndDouble(br);
            listVar = new ScanVarFromText(br).getListNomiVar();
            br.close();
            br = new BufferedReader(new StringReader(pl_text));
            br = splitterBoundsAndDouble(br);
            ScanFoFromLine foFromString = new ScanFoFromLine(lineFo, listVar);
            fo = foFromString.getFOFunction();
            scanConst = new ScanConstraintFromLine(br, listVar);
        } 
        finally {
            if (br != null) {
                br.close();
            }
        }
        PLProblem pl = CreatePLProblem.create(fo, scanConst.getConstraints(), listVar, scanConst.getArraysProblem(), true);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor for use with the problem statement in MPS format stored in a String.
     */
    public MILP(String mps_input, FormatType format) throws Exception {
        Objects.requireNonNull(mps_input, "mps_input must not be null");
        if (format != FormatType.MPS) {
            throw new LPException("FormatType must be MPS for this constructor");
        }
        PLProblem pl = CreatePLProblem.createFromMPS(mps_input, true);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor for use with the problem statement in MPS format stored in a file.
     */
    public MILP(Path path, FormatType format) throws Exception {
        Objects.requireNonNull(path, "path must not be null");
        if (format != FormatType.MPS) {
            throw new LPException("FormatType must be MPS for this constructor");
        }
        PLProblem pl;
        try (BufferedReader br = Files.newBufferedReader(path)) {
            pl = CreatePLProblem.createFromMPS(br, true);
        }
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    private static String joinOrThrow(ArrayList<String> text) throws LPException {
        if (text == null || text.isEmpty()) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg12"));
        }
        return String.join(System.lineSeparator(), text);
    }

    /**
     * Constructor of a MILP2 object for solving problems formulated in inequality format contained in an ArrayList.
     */
    public MILP(ArrayList<String> inequality) throws Exception {
        this(joinOrThrow(inequality));
    }

    /**
     * Constructor of a MILP2 object for solving problems formulated in inequality format contained in an external file.
     */
    public MILP(Path path) throws Exception {
        Objects.requireNonNull(path, "path must not be null");
        BufferedReader br = null;
        ScanConstraintFromLine scanConst;
        ArrayList<String> listVar;
        LinearObjectiveFunction fo;
        try {
            br = Files.newBufferedReader(path);
            br = splitterBounds(br);
            String lineFo = new CheckSintaxText(br).getLineFO();
            br.close();
            br = Files.newBufferedReader(path);
            br = splitterBoundsAndDouble(br);
            listVar = new ScanVarFromText(br).getListNomiVar();
            br.close();
            br = Files.newBufferedReader(path);
            br = splitterBoundsAndDouble(br);
            ScanFoFromLine foFromString = new ScanFoFromLine(lineFo, listVar);
            fo = foFromString.getFOFunction();
            scanConst = new ScanConstraintFromLine(br, listVar);
        } finally {
            if (br != null) {
                br.close();
            }
        }
        PLProblem pl = CreatePLProblem.create(fo, scanConst.getConstraints(), listVar, scanConst.getArraysProblem(), true);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in matrix format.
     */
    public MILP(LinearObjectiveFunction fo, ArrayList<Constraint> constraints) throws Exception {
        Objects.requireNonNull(fo, "LinearObjectiveFunction must not be null");
        if (constraints == null) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg13"));
        }
        PLProblem pl = CreatePLProblem.create(fo, constraints, true, null);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in matrix format.
     */
    public MILP(LinearObjectiveFunction fo, ListConstraints constraints) throws Exception {
        this(fo, requireConstraints(constraints));
    }

    private static ArrayList<Constraint> requireConstraints(ListConstraints constraints) throws LPException {
        if (constraints == null) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg13"));
        }
        return constraints.getListConstraint();
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in coefficient format.
     */
    public MILP(Input input) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Session session = Context.createNewSession();
        PLProblem pl;
        try {
            DataSource ds = session.createDataSource(input);
            pl = CreatePLProblem.create(ds, true);
            pl.configureBinary();
            pl.configureSemicont();
        } finally {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.MILP.msg1"));
            session.close();
        }
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in coefficient format with an explicit session.
     */
    public MILP(Input input, Session session) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Objects.requireNonNull(session, "Session must not be null");
        DataSource ds = session.createDataSource(input);
        PLProblem pl = CreatePLProblem.create(ds, true);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in sparse or coefficient format with an explicit session.
     */
    public MILP(Input input, Session session, FormatType format) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Objects.requireNonNull(session, "Session must not be null");
        DataSource ds = session.createDataSource(input);
        PLProblem pl;
        if (format == FormatType.SPARSE) {
            pl = CreatePLProblem.createFromSparse(ds, true);
        } else if (format == FormatType.COEFF) {
            pl = CreatePLProblem.create(ds, true);
        } else {
            throw new LPException("Unsupported FormatType for Input constructor: " + format);
        }
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems expressed in sparse or coefficient format.
     */
    public MILP(Input input, FormatType format) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Session session = Context.createNewSession();
        PLProblem pl;
        try {
            DataSource ds = session.createDataSource(input);
            if (format == FormatType.SPARSE) {
                pl = CreatePLProblem.createFromSparse(ds, true);
            } else if (format == FormatType.COEFF) {
                pl = CreatePLProblem.create(ds, true);
            } else {
                throw new LPException("Unsupported FormatType for Input constructor: " + format);
            }
            pl.configureBinary();
            pl.configureSemicont();
        } finally {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.MILP.msg1"));
            session.close();
        }
        this.originalProblem = pl;
    }

    /**
     * Constructor of a MILP2 object for solving problems formulated in JSON format.
     */
    public MILP(JsonProblem pl_json) throws Exception {
        Objects.requireNonNull(pl_json, "JsonProblem must not be null");
        BufferedReader br = null;
        ArrayList<String> listVar;
        LinearObjectiveFunction fo;
        ScanConstraintFromJson scanCons;
        try {
            br = pl_json.getBufferedReader();
            ScanSintaxJson scanJson = new ScanSintaxJson(br);
            br.close();
            br = null;
            listVar = scanJson.getListNomiVar();
            fo = scanJson.getFo();
            br = pl_json.getBufferedReader();
            scanCons = new ScanConstraintFromJson(br, listVar);
        } finally {
            if (br != null) {
                br.close();
            }
        }
        PLProblem pl = CreatePLProblem.create(fo, scanCons.getConstraints(), true, listVar);
        pl.configureBinary();
        pl.configureSemicont();
        this.originalProblem = pl;
    }

    public int getNumMaxIterationForSingleSimplex() {
        return numMaxIteration;
    }

    public MILP setNumMaxIterationForSingleSimplex(int num_max_iteration) throws SimplexException {
        if (num_max_iteration <= 0) {
            throw new SimplexException(RB.getString("it.ssc.pl.milp.MILP.msg7"));
        }
        this.numMaxIteration = num_max_iteration;
        return this;
    }

    public int getNumMaxSimplexs() {
        return numMaxSimplex;
    }

    public void setNumMaxSimplexs(int num_max_simplex) {
        if (num_max_simplex <= 0) {
            throw new IllegalArgumentException("num_max_simplex must be positive: " + num_max_simplex);
        }
        this.numMaxSimplex = num_max_simplex;
    }

    public MILP setEpsilon(EPSILON epsilon) {
        epsilons.epsilon = Objects.requireNonNull(epsilon, "epsilon must not be null");
        return this;
    }

    public MILP setCEpsilon(EPSILON cepsilon) {
        epsilons.cepsilon = Objects.requireNonNull(cepsilon, "cepsilon must not be null");
        return this;
    }

    public MILP setIEpsilon(EPSILON iepsilon) {
        epsilons.iepsilon = Objects.requireNonNull(iepsilon, "iepsilon must not be null");
        return this;
    }

    public EPSILON getEpsilon() {
        return epsilons.epsilon;
    }

    public EPSILON getIepsilon() {
        return epsilons.iepsilon;
    }

    public EPSILON getCepsilon() {
        return epsilons.cepsilon;
    }

    public MILPThreadsNumber getThreadNumber() {
        return threadNumber;
    }

    public MILP setThreadsNumber(MILPThreadsNumber lpThreadsNumber) {
        this.threadNumber = Objects.requireNonNull(lpThreadsNumber, "lpThreadsNumber must not be null");
        this.customThreadCount = null;
        return this;
    }

    public MILP setThreadsNumber(int numThreads) {
        if (numThreads <= 0) {
            throw new IllegalArgumentException("numThreads must be positive: " + numThreads);
        }
        this.customThreadCount = numThreads;
        try {
            this.threadNumber = MILPThreadsNumber.valueOf("N_" + numThreads);
        } catch (IllegalArgumentException ignored) {
            this.threadNumber = MILPThreadsNumber.AUTO;
        }
        return this;
    }

    @Deprecated
    public MILP setThreadNumber(MILPThreadsNumber lthreadNumber) {
        this.threadNumber = Objects.requireNonNull(lthreadNumber, "lthreadNumber must not be null");
        this.customThreadCount = null;
        return this;
    }

    private int resolveEffectiveThreads() {
        int requested = (customThreadCount != null) ? customThreadCount : threadNumber.getThread();
        int availableCpus = Runtime.getRuntime().availableProcessors();
        int platformMax = MILPThreadsNumber.getPlatformMaxThreads();
        if (requested > platformMax) {
            logger.log(
                    SscLevel.WARNING,
                    "Richiesti " + requested + " thread, ma sulla piattaforma corrente "
                            + "(CPU disponibili: " + availableCpus
                            + ", massimo supportato dal motore: " + MILPThreadsNumber.MAX_PLATFORM_THREADS
                            + ") vengono utilizzati al massimo " + platformMax + " thread.");
            return platformMax;
        }
        return Math.max(1, requested);
    }

    public boolean isJustTakeFeasibleSolution() {
        return isJustTakeFeasibleSolution;
    }

    public MILP setJustTakeFeasibleSolution(boolean isJustTakeFeasibleSolution) {
        this.isJustTakeFeasibleSolution = isJustTakeFeasibleSolution;
        return this;
    }

    /**
     * Sets the algorithmic search strategy profile (default {@link StrategyProfile#AUTO}).
     *
     * <p>Profiles control only algorithmic parameters (cutting planes, probing, strong
     * branching, diving, RINS cadence, and node-selection balance). Numerical tolerances
     * are never altered by any profile.</p>
     *
     * <pre>{@code
     * MILP milp = new MILP(path, FormatType.MPS)
     *         .setStrategyProfile(StrategyProfile.CUTS_HEAVY);
     * milp.resolve();
     * }</pre>
     *
     * @param strategyProfile non-null strategy profile
     * @return this MILP instance for chaining
     * @see StrategyProfile
     * @see #getLastResolvedProfile()
     */
    public MILP setStrategyProfile(StrategyProfile strategyProfile) {
        this.strategyProfile = Objects.requireNonNull(strategyProfile, "strategyProfile must not be null");
        return this;
    }

    /**
     * Returns the configured search strategy profile (default {@link StrategyProfile#AUTO}).
     *
     * @return configured {@link StrategyProfile}
     */
    public StrategyProfile getStrategyProfile() {
        return this.strategyProfile;
    }

    /**
     * Enables or disables online dynamic Branch-and-Cut adaptation (enabled by default).
     *
     * <p>When enabled, worker threads adapt three runtime controls around the active
     * {@link StrategyProfile} without altering numerical tolerances:</p>
     * <ul>
     *   <li><b>Adaptive rounding frequency:</b> backs off exponentially after consecutive
     *       misses and resets immediately whenever a new incumbent is discovered.</li>
     *   <li><b>EMA-guided tree cuts:</b> tracks the empirical bound-improvement / pruning
     *       rate of in-tree cuts and scales depth and separation cadence automatically.</li>
     *   <li><b>Gap-aware Best-Bound / Best-Estimate balance:</b> shifts toward Best-Bound
     *       as the relative gap closes, toward Best-Estimate during sustained primal stalls,
     *       and mixes 10% Best-Bound even before the first incumbent to handle infeasible models.</li>
     * </ul>
     *
     * @param enabled {@code true} to enable online adaptation (default), {@code false} for static parameters
     * @return this MILP instance for chaining
     */
    public MILP setDynamicAdaptation(boolean enabled) {
        this.dynamicAdaptation = enabled;
        return this;
    }

    /**
     * Returns whether online dynamic Branch-and-Cut adaptation is enabled.
     *
     * @return {@code true} if online adaptation is enabled
     */
    public boolean isDynamicAdaptation() {
        return this.dynamicAdaptation;
    }

    /**
     * Enables or disables extraction of the 18 structural and Root-LP features even when
     * the profile is not {@link StrategyProfile#AUTO} (useful for diagnostics or offline
     * benchmarking). When {@link StrategyProfile#AUTO} is active, features are always
     * extracted automatically.
     *
     * @param enabled {@code true} to retain model features after the next {@link #resolve()}
     * @return this MILP instance for chaining
     * @see #getLastModelFeatures()
     * @see #getModelFeatureNames()
     */
    public MILP setExtractFeatures(boolean enabled) {
        this.extractFeatures = enabled;
        return this;
    }

    /**
     * Returns the concrete strategy profile actually applied during the last {@link #resolve()}
     * call (for example, the profile selected when {@link StrategyProfile#AUTO} was configured).
     *
     * @return resolved {@link StrategyProfile}
     */
    public StrategyProfile getLastResolvedProfile() {
        return (this.lastStats != null) ? this.lastStats.resolvedProfile : this.strategyProfile;
    }

    /**
     * Returns a copy of the 18 structural/Root-LP features extracted during the last
     * {@link #resolve()} call, or {@code null} if feature extraction was not triggered.
     *
     * @return feature vector or {@code null}
     */
    public double[] getLastModelFeatures() {
        if (this.lastStats == null || this.lastStats.modelFeatures == null) {
            return null;
        }
        return this.lastStats.modelFeatures.toArray();
    }

    /**
     * Returns the ordered names of the 18 structural/Root-LP features.
     *
     * @return copy of feature names array
     */
    public static String[] getModelFeatureNames() {
        return ModelFeatures.getNamesCopy();
    }

    /**
     * Returns the number of Branch-and-Cut nodes explored during the last {@link #resolve()} call.
     *
     * @return nodes explored, or {@code 0} if not yet solved
     */
    public long getLastNodesExplored() {
        return (this.lastStats != null) ? this.lastStats.nodesExplored.get() : 0L;
    }

    /**
     * Returns the number of LP solves performed during the last {@link #resolve()} call.
     *
     * @return LP solves, or {@code 0} if not yet solved
     */
    public long getLastLpSolves() {
        return (this.lastStats != null) ? this.lastStats.lpSolves.get() : 0L;
    }

    /**
     * Returns the number of cutting planes added during the last {@link #resolve()} call.
     *
     * @return cuts added, or {@code 0} if not yet solved
     */
    public int getLastCutsAdded() {
        return (this.lastStats != null) ? this.lastStats.cutsAdded.get() : 0;
    }

    public MILP setTitle(String title) {
        this.title = title;
        return this;
    }

    public GoalType getGoalType() {
        if (originalProblem.getTarget_fo() == TARGET_FO.MAX) {
            return GoalType.MAX;
        }
        return GoalType.MIN;
    }

    public SolutionType resolve() throws Exception {
        if (title != null) {
            logger.log(SscLevel.INFO, RB.format("it.ssc.pl.milp.MILP.msg13") + " \"" + title + "\"");
        }
        int effectiveThreads = resolveEffectiveThreads();
        logger.log(SscLevel.INFO, RB.format("it.ssc.pl.milp.MILP2.msg10") + effectiveThreads);
        meta.put("threads", effectiveThreads);
        meta.put("cepsilon", epsilons.cepsilon.toString());

        if (!hasIntegerOrSemicontOrSos()) {
            throw new LPException(RB.format("it.ssc.pl.milp.MILP.msg12"));
        }

        long start = System.currentTimeMillis();
        this.relaxedSolution = null;
        this.optimalSolution = null;
        this.typeSolution = SolutionType.VUOTUM;

        MipModel canonicalModel = buildCanonicalModel(originalProblem);
        SolverConfig config = new SolverConfig(
                epsilons,
                effectiveThreads,
                numMaxSimplex,
                numMaxIteration,
                isJustTakeFeasibleSolution);
        config.strategyProfile = this.strategyProfile;
        config.enableDynamicAdaptation = this.dynamicAdaptation;
        config.extractFeatures = this.extractFeatures;

        BranchAndCutSolver solver = new BranchAndCutSolver(canonicalModel, config);
        BranchAndCutSolver.SolveOutcome outcome = solver.solve();
        this.lastStats = outcome.stats;

        this.typeSolution = outcome.status;
        if (outcome.relaxedValues != null) {
            this.relaxedSolution = new MILP2Solution(
                    SolutionType.OPTIMUM, originalProblem, outcome.relaxedValues, false);
        }
        if (outcome.incumbentValues != null
                && (this.typeSolution == SolutionType.OPTIMUM || this.typeSolution == SolutionType.FEASIBLE)) {
            boolean feasOnly = (this.typeSolution == SolutionType.FEASIBLE);
            this.optimalSolution = new MILP2Solution(
                    this.typeSolution, originalProblem, outcome.incumbentValues, feasOnly);
        }

        long end = System.currentTimeMillis();
        SolverStats st = outcome.stats;
        int lpSolves = (int) st.lpSolves.get();

        if (this.typeSolution == SolutionType.MAX_NUM_SIMPLEX) {
            logger.log(SscLevel.WARNING, RB.format("it.ssc.pl.milp.MILP.msg8") + numMaxSimplex);
            logger.log(SscLevel.NOTE, RB.format("it.ssc.pl.milp.MILP.msg9"));
        }

        logger.log(SscLevel.TIME, RB.format("it.ssc.pl.milp.MILP.msg2", RB.getHhMmSsMmm((end - start))));
        meta.put("optimizationDuration", RB.getHhMmSsMmm((end - start)));
        logger.log(SscLevel.INFO, RB.getString("it.ssc.pl.milp.MILP.msg3") + lpSolves);
        meta.put("numberOfSimplices", lpSolves);
        meta.put("strategyProfile", st.resolvedProfile.name());
        meta.put("dynamicAdaptation", st.dynamicAdaptationEnabled);

        logDiagnostics(st);

        if (this.typeSolution == SolutionType.OPTIMUM) {
            logger.log(SscLevel.INFO, RB.getString("it.ssc.pl.milp.MILP.msg4"));
        }
        return this.typeSolution;
    }

    public MILP resolve(Object nullable) throws Exception {
        this.resolve();
        return this;
    }

    public Solution getRelaxedSolution() {
        return this.relaxedSolution;
    }

    public Solution getSolution() throws SimplexException {
        if (this.optimalSolution == null) {
            throw new SolutionNotAvailableException(RB.getString("it.ssc.pl.milp.LP.msg10"));
        }
        return this.optimalSolution;
    }

    public double[] getValuesSolution() throws SimplexException {
        if (this.optimalSolution == null) {
            throw new SolutionNotAvailableException(RB.getString("it.ssc.pl.milp.LP.msg10"));
        }
        return this.optimalSolution.getValuesSolution();
    }

    public JsonSolution getSolutionAsJson(SolutionDetail... option) throws SimplexException {
        Solution[] solution = { null, null };
        meta.put("title", title);
        TARGET_FO target = originalProblem.getTarget_fo();
        if (this.typeSolution == SolutionType.OPTIMAL || this.typeSolution == SolutionType.FEASIBLE) {
            solution = new Solution[] { this.getSolution(), this.getRelaxedSolution() };
        }
        return new JsonSolution(meta, target, typeSolution, solution, option);
    }

    private boolean hasIntegerOrSemicontOrSos() {
        for (Var v : originalProblem.getVariables()) {
            if (v.getType() == TYPE_VAR.BINARY || v.getType() == TYPE_VAR.INTEGER || v.isSemicon()) {
                return true;
            }
        }
        return originalProblem.existGroupsSos();
    }

    private void logDiagnostics(SolverStats st) {
        double lpMs = st.lpTimeNanos.get() / 1_000_000.0;
        double cutMs = st.cutTimeNanos.get() / 1_000_000.0;
        double preMs = st.presolveTimeNanos.get() / 1_000_000.0;
        String msg = String.format(
                "MILP2 B&C Stats -> Profile: %s (adaptive=%s) | Nodes: %d | LP solves: %d | Simplex iters: %d | LP time: %.2f ms | "
                        + "Presolve: %dx%d -> %dx%d (fixed=%d, tight=%d, %.2f ms) | "
                        + "Cuts gen/add: %d/%d [GMI=%d, MIR=%d, Cover=%d, Clique=%d, Flow=%d] (%.2f ms) | "
                        + "Heuristics: %d",
                st.resolvedProfile,
                st.dynamicAdaptationEnabled,
                st.nodesExplored.get(),
                st.lpSolves.get(),
                st.simplexIterations.get(),
                lpMs,
                st.presolveRowsBefore, st.presolveColsBefore,
                st.presolveRowsAfter, st.presolveColsAfter,
                st.presolveFixedVars, st.presolveBoundTightenings, preMs,
                st.cutsGenerated.get(), st.cutsAdded.get(),
                st.gmiCuts.get(), st.mirCuts.get(), st.coverCuts.get(),
                st.cliqueCuts.get(), st.flowCoverCuts.get(), cutMs,
                st.heuristicSolutions.get());
        logger.log(SscLevel.INFO, msg);
    }

    private static MipModel buildCanonicalModel(PLProblem pl) {
        Var[] vars = pl.getVariables();
        int n = vars.length;
        boolean maximize = (pl.getTarget_fo() == TARGET_FO.MAX);

        ObjectiveFunctionImpl fo = pl.getObjFunction();
        double[] obj = new double[n];
        double[] lb = new double[n];
        double[] ub = new double[n];
        byte[] varType = new byte[n];
        boolean[] isSemi = new boolean[n];
        double[] semiLb = new double[n];
        double[] semiUb = new double[n];
        String[] varNames = new String[n];

        for (int j = 0; j < n; j++) {
            double cj = fo.getCj(j);
            obj[j] = maximize ? -cj : cj;
            Var v = vars[j];
            lb[j] = v.getLower();
            ub[j] = v.getUpper();
            if (v.getType() == TYPE_VAR.BINARY) {
                varType[j] = MipModel.VAR_BINARY;
            } else if (v.getType() == TYPE_VAR.INTEGER) {
                varType[j] = MipModel.VAR_INTEGER;
            } else {
                varType[j] = MipModel.VAR_CONTINUOUS;
            }
            isSemi[j] = v.isSemicon();
            semiLb[j] = v.getLowerSemicon();
            semiUb[j] = v.getUpperSemicon();
            varNames[j] = v.getName();
        }

        ArrayList<InternalConstraint> listCons = pl.getListConstraint();
        int m = listCons.size();
        int[][] rowCols = new int[m][];
        double[][] rowVals = new double[m][];
        double[] rowLhs = new double[m];
        double[] rowRhs = new double[m];

        for (int i = 0; i < m; i++) {
            InternalConstraint ic = listCons.get(i);
            double[] ai = ic.getAi();
            int nnz = 0;
            for (int j = 0; j < n; j++) {
                if (ai[j] != 0.0) {
                    nnz++;
                }
            }
            int[] cols = new int[nnz];
            double[] vals = new double[nnz];
            int p = 0;
            for (int j = 0; j < n; j++) {
                if (ai[j] != 0.0) {
                    cols[p] = j;
                    vals[p] = ai[j];
                    p++;
                }
            }
            rowCols[i] = cols;
            rowVals[i] = vals;
            InternalConstraint.TYPE_CONSTR t = ic.getType();
            double bi = ic.getBi();
            if (t == InternalConstraint.TYPE_CONSTR.LE) {
                rowLhs[i] = Double.NEGATIVE_INFINITY;
                rowRhs[i] = bi;
            } else if (t == InternalConstraint.TYPE_CONSTR.GE) {
                rowLhs[i] = bi;
                rowRhs[i] = Double.POSITIVE_INFINITY;
            } else {
                rowLhs[i] = bi;
                rowRhs[i] = bi;
            }
        }

        List<MipModel.SosConstraint> sosList = new ArrayList<>();
        ArrayList<SosGroup> groups = pl.getSosGroup();
        if (groups != null) {
            for (int g = 0; g < groups.size(); g++) {
                SosGroup sg = groups.get(g);
                int type = (sg.typeSos == TYPE_SOS_GROUP.SOS1
                        || sg.typeSos == TYPE_SOS_GROUP.SOS1_BIN
                        || sg.typeSos == TYPE_SOS_GROUP.SOS1_BIN_FORCE
                        || sg.typeSos == TYPE_SOS_GROUP.SOS1_INT)
                        ? MipModel.SOS_TYPE_1
                        : MipModel.SOS_TYPE_2;
                boolean forced = (sg.typeSos == TYPE_SOS_GROUP.SOS1_BIN_FORCE
                        || sg.typeSos == TYPE_SOS_GROUP.SOS2_BIN_FORCE);
                boolean binary = (sg.typeSos == TYPE_SOS_GROUP.SOS1_BIN
                        || sg.typeSos == TYPE_SOS_GROUP.SOS1_BIN_FORCE
                        || sg.typeSos == TYPE_SOS_GROUP.SOS2_BIN
                        || sg.typeSos == TYPE_SOS_GROUP.SOS2_BIN_FORCE);
                int[] idx = new int[sg.listVar.size()];
                for (int k = 0; k < idx.length; k++) {
                    idx[k] = sg.listVar.get(k).index;
                }
                sosList.add(new MipModel.SosConstraint(type, forced, binary, idx));
            }
        }

        return new MipModel(
                n, m, maximize, obj, 0.0, lb, ub, varType,
                isSemi, semiLb, semiUb, varNames,
                rowCols, rowVals, rowLhs, rowRhs, sosList);
    }
}
