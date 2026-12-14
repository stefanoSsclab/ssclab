package org.ssclab.pl.milp;

import static org.ssclab.pl.milp.util.CsvSplitter.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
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
import org.ssclab.pl.milp.scanjson.ScanConstraintFromJson;
import org.ssclab.pl.milp.scanjson.ScanSintaxJson;
import org.ssclab.pl.milp.scantext.CheckSintaxText;
import org.ssclab.pl.milp.scantext.ScanConstraintFromLine;
import org.ssclab.pl.milp.scantext.ScanFoFromLine;
import org.ssclab.pl.milp.scantext.ScanVarFromText;
import org.ssclab.pl.milp.simplex.SimplexException;
import org.ssclab.pl.milp.util.LPThreadsNumber;
import org.ssclab.pl.milp2.LpSolver;
import org.ssclab.pl.milp2.MipModel;
import org.ssclab.pl.milp2.SolverConfig;
import org.ssclab.pl.milp2.SolverStats;
import org.ssclab.ref.Input;

/**
 * Modern Linear Programming (LP) solver backed by sparse matrices, LP presolve,
 * optional Ruiz equilibration scaling, and the bounded-variable Revised Dual Simplex
 * engine with Sparse LU factorization (Markowitz ordering, PFI eta updates), DSE pricing,
 * BFRT, and Harris two-pass ratio test.
 */
public final class LP {

    public static double NaN = Double.NaN;
    private static final Logger logger = SscLogger.getLogger();

    private final PLProblem originalProblem;
    private final TARGET_FO target;
    private final Epsilons epsilons = new Epsilons();
    private final Meta meta = new Meta();

    private long numMaxIteration = 100_000_000L;
    private boolean isJustTakeFeasibleSolution = false;
    private SolutionType typeSolution;
    private Solution solutionPl;
    private DualSolution dualSolutionPl;
    private String title;

    static {
        logger.log(Level.INFO, " ");
        logger.log(Level.INFO, "##############################################");
        logger.log(Level.INFO, RB.getString("it.ssc.context.Session_Impl.msg0"));
        logger.log(Level.INFO, "##############################################");
        logger.log(Level.INFO, " ");
    }

    /**
     * Constructor for use with the problem statement in text format stored in a String.
     */
    public LP(String pl_text) throws Exception {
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
        } finally {
            if (br != null) {
                br.close();
            }
        }
        this.originalProblem = CreatePLProblem.create(fo, scanConst.getConstraints(), listVar, scanConst.getArraysProblem(), false);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor for use with the problem statement in MPS format stored in a String.
     */
    public LP(String mps_input, FormatType format) throws Exception {
        Objects.requireNonNull(mps_input, "mps_input must not be null");
        if (format != FormatType.MPS) {
            throw new LPException("FormatType must be MPS for this constructor");
        }
        this.originalProblem = CreatePLProblem.createFromMPS(mps_input, false);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor for use with the problem statement in MPS format stored in a file.
     */
    public LP(Path path, FormatType format) throws Exception {
        Objects.requireNonNull(path, "path must not be null");
        if (format != FormatType.MPS) {
            throw new LPException("FormatType must be MPS for this constructor");
        }
        try (BufferedReader br = Files.newBufferedReader(path)) {
            this.originalProblem = CreatePLProblem.createFromMPS(br, false);
        }
        this.target = originalProblem.getTarget_fo();
    }

    private static String joinOrThrow(ArrayList<String> text) throws LPException {
        if (text == null || text.isEmpty()) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg12"));
        }
        return String.join(System.lineSeparator(), text);
    }

    /**
     * Constructor for use with the problem statement in text format stored in an ArrayList.
     */
    public LP(ArrayList<String> text) throws Exception {
        this(joinOrThrow(text));
    }

    /**
     * Constructor for use with the problem statement in text format stored in an external file.
     */
    public LP(Path path) throws Exception {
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
        this.originalProblem = CreatePLProblem.create(fo, scanConst.getConstraints(), listVar, scanConst.getArraysProblem(), false);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in matrix format.
     */
    public LP(LinearObjectiveFunction fo, ArrayList<Constraint> constraints) throws Exception {
        Objects.requireNonNull(fo, "LinearObjectiveFunction must not be null");
        if (constraints == null) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg13"));
        }
        this.originalProblem = CreatePLProblem.create(fo, constraints, false, null);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in matrix format.
     */
    public LP(LinearObjectiveFunction fo, ListConstraints constraints) throws Exception {
        Objects.requireNonNull(fo, "LinearObjectiveFunction must not be null");
        if (constraints == null) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg13"));
        }
        this.originalProblem = CreatePLProblem.create(fo, constraints.getListConstraint(), false, null);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in sparse or coefficient format.
     */
    public LP(Input input, Session session, FormatType format) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Objects.requireNonNull(session, "Session must not be null");
        DataSource dataSource = session.createDataSource(input);
        if (format == FormatType.SPARSE) {
            this.originalProblem = CreatePLProblem.createFromSparse(dataSource, false);
        } 
        else if (format == FormatType.COEFF) {
            this.originalProblem = CreatePLProblem.create(dataSource, false);
        } 
        else {
            throw new LPException("Unsupported FormatType for Input constructor: " + format);
        }
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in sparse or coefficient format.
     */
    public LP(Input input, FormatType format) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Session session = Context.createNewSession();
        try {
            DataSource dataSource = session.createDataSource(input);
            if (format == FormatType.SPARSE) {
                this.originalProblem = CreatePLProblem.createFromSparse(dataSource, false);
            } 
            else if (format == FormatType.COEFF) {
                this.originalProblem = CreatePLProblem.create(dataSource, false);
            } 
            else {
                throw new LPException("Unsupported FormatType for Input constructor: " + format);
            }
            this.target = originalProblem.getTarget_fo();
        } finally {
            session.close();
        }
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in coefficient format.
     */
    public LP(Input input) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Session session = Context.createNewSession();
        try {
            DataSource dataSource = session.createDataSource(input);
            this.originalProblem = CreatePLProblem.create(dataSource, false);
            this.target = originalProblem.getTarget_fo();
        } 
        finally {
            session.close();
        }
    }

    /**
     * Constructor of an LP2 object for solving problems expressed in coefficient format.
     */
    public LP(Input input, Session session) throws Exception {
        Objects.requireNonNull(input, "Input must not be null");
        Objects.requireNonNull(session, "Session must not be null");
        DataSource dataSource = session.createDataSource(input);
        this.originalProblem = CreatePLProblem.create(dataSource, false);
        this.target = originalProblem.getTarget_fo();
    }

    /**
     * Constructor of an LP2 object for solving problems formulated in JSON format.
     */
    public LP(JsonProblem pl_json) throws Exception {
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
        ArrayList<Constraint> constraints = scanCons.getConstraints();
        if (constraints == null) {
            throw new LPException(RB.getString("it.ssc.pl.milp.LP.msg13"));
        }
        this.originalProblem = CreatePLProblem.create(fo, constraints, false, listVar);
        this.target = originalProblem.getTarget_fo();
    }

    public LP setEpsilon(EPSILON epsilon) {
        this.epsilons.epsilon = Objects.requireNonNull(epsilon, "epsilon must not be null");
        return this;
    }

    public LP setCEpsilon(EPSILON epsilon) {
        this.epsilons.cepsilon = Objects.requireNonNull(epsilon, "cepsilon must not be null");
        return this;
    }

    public EPSILON getEpsilon() {
        return this.epsilons.epsilon;
    }

    public EPSILON getCEpsilon() {
        return this.epsilons.cepsilon;
    }

    public LP setNumMaxIteration(long num_max_iteration) throws LPException {
        if (num_max_iteration <= 0) {
            throw new LPException("Il numero massimo di iterazioni deve essere un numero positivo");
        }
        this.numMaxIteration = num_max_iteration;
        return this;
    }

    public long getNumMaxIteration() {
        return this.numMaxIteration;
    }

    public SolutionType resolve() throws Exception {
        if (title != null) {
            logger.log(SscLevel.INFO, RB.format("it.ssc.pl.milp.MILP.msg13") + " \"" + title + "\"");
        }
        meta.put("threads", 1);
        meta.put("cepsilon", epsilons.cepsilon.toString());
        logger.log(SscLevel.INFO, RB.format("it.ssc.pl.milp.LP.msg11") + 1);
        logger.log(Level.INFO, "---------------------------------------------");

        long start = System.currentTimeMillis();
        this.solutionPl = null;
        this.dualSolutionPl = null;
        this.typeSolution = SolutionType.VUOTUM;

        int maxIter = (numMaxIteration > Integer.MAX_VALUE) ? Integer.MAX_VALUE : (int) numMaxIteration;
        MipModel canonicalModel = buildCanonicalLpModel(originalProblem);
        SolverConfig config = new SolverConfig(epsilons, 1, 1, maxIter, isJustTakeFeasibleSolution);

        LpSolver solver = new LpSolver(canonicalModel, config);
        LpSolver.LpOutcome outcome = solver.solve();
        long end = System.currentTimeMillis();

        this.typeSolution = outcome.status;
        if ((typeSolution == SolutionType.OPTIMUM || typeSolution == SolutionType.FEASIBLE)
                && outcome.solutionValues != null) {
            this.solutionPl = new MILP2Solution(
                    typeSolution, originalProblem, outcome.solutionValues, isJustTakeFeasibleSolution);
            if (typeSolution == SolutionType.OPTIMUM
                    && !isJustTakeFeasibleSolution
                    && outcome.dualValues != null
                    && outcome.reducedCosts != null) {
                this.dualSolutionPl = new DualSolutionImpl(
                        typeSolution, originalProblem, outcome.solutionValues,
                        outcome.dualValues, outcome.reducedCosts);
            }
        }

        if (typeSolution == SolutionType.MAX_ITERATIUM) {
            logger.log(SscLevel.WARNING, RB.getString("org.ssclab.pl.milp.simplex.msg4") + " " + numMaxIteration);
        }

        meta.put("iterationsLP", Long.valueOf(outcome.iterations));
        meta.put("optimizationDuration", RB.getHhMmSsMmm(end - start));

        logger.log(SscLevel.INFO, RB.getString("it.ssc.pl.milp.LP.msg5") + outcome.iterations);
        logger.log(SscLevel.TIME, RB.format("it.ssc.pl.milp.LP.msg6", RB.getHhMmSsMmm(end - start)));
        logDiagnostics(outcome);

        if (typeSolution == SolutionType.FEASIBLE || typeSolution == SolutionType.OPTIMUM) {
            logAccuracy(outcome.meanError, outcome.maxError, isJustTakeFeasibleSolution);
        }

        return typeSolution;
    }

    public LP resolve(Object nullable) throws Exception {
        this.resolve();
        return this;
    }

    /**
     * @deprecated LP2 does not materialize the standardized dense matrix A in memory or on disk; always returns {@code null}.
     */
    @Deprecated
    public double[][] getStandartMatrixA() throws SimplexException, IOException {
        return null;
    }

    /**
     * @deprecated LP2 does not materialize the standardized RHS vector B; always returns {@code null}.
     */
    @Deprecated
    public double[] getStandartVectorB() {
        return null;
    }

    /**
     * @deprecated LP2 does not materialize the standardized cost vector C; always returns {@code null}.
     */
    @Deprecated
    public double[] getStandartVectorC() {
        return null;
    }

    public Solution getSolution() throws SimplexException {
        if (this.solutionPl == null) {
            throw new SolutionNotAvailableException(RB.getString("it.ssc.pl.milp.LP.msg10"));
        }
        return this.solutionPl;
    }

    /**
     * Returns the optimal dual solution expressed in the coordinate space of the
     * original primal LP formulation (shadow prices, reduced costs, and dual objective value).
     *
     * @return the {@link DualSolution} associated with the optimal primal solution
     * @throws SimplexException (specifically {@link SolutionNotAvailableException}) if no optimal
     *         dual solution is available (e.g. problem not solved, infeasible, unbounded,
     *         iteration limit reached, or solved in feasible-only mode)
     */
    public DualSolution getDualSolution() throws SimplexException {
        if (this.dualSolutionPl == null) {
            throw new SolutionNotAvailableException(RB.getString("it.ssc.pl.milp.LP.msg10"));
        }
        return this.dualSolutionPl;
    }

    public double[] getValuesSolution() throws SimplexException {
        if (this.solutionPl == null) {
            throw new SolutionNotAvailableException(RB.getString("it.ssc.pl.milp.LP.msg10"));
        }
        return this.solutionPl.getValuesSolution();
    }

    /**
     * @deprecated Dual Simplex on a single LP executes single-threaded; always returns {@code false}.
     */
    @Deprecated
    public boolean isParallelSimplex() {
        return false;
    }

    /**
     * @deprecated Dual Simplex on a single LP executes single-threaded; this setter is a no-op and returns {@code this}.
     */
    @Deprecated
    public LP setParallelSimplex(boolean isParallelSimplex) {
        return this;
    }

    /**
     * @deprecated Dual Simplex on a single LP executes single-threaded; always returns {@link LPThreadsNumber#N_1}.
     */
    @Deprecated
    public LPThreadsNumber getThreadsNumber() {
        return LPThreadsNumber.N_1;
    }

    /**
     * @deprecated Dual Simplex on a single LP executes single-threaded; thread count is fixed at 1 and this setter is a no-op returning {@code this}.
     */
    @Deprecated
    public LP setThreadsNumber(LPThreadsNumber threadsNumber) {
        return this;
    }

    public boolean isJustTakeFeasibleSolution() {
        return isJustTakeFeasibleSolution;
    }

    public LP setJustTakeFeasibleSolution(boolean isStopPhase2) {
        this.isJustTakeFeasibleSolution = isStopPhase2;
        return this;
    }

    public LP setTitle(String title) {
        this.title = title;
        return this;
    }

    public JsonSolution getSolutionAsJson(SolutionDetail... option) throws SimplexException {
        Solution[] solution = { null };
        meta.put("title", title);
        if (this.typeSolution == SolutionType.OPTIMAL || this.typeSolution == SolutionType.FEASIBLE) {
            solution = new Solution[] { this.getSolution() };
        }
        return new JsonSolution(this.meta, this.target, typeSolution, solution, this.dualSolutionPl, option);
    }

    public GoalType getGoalType() {
        if (target == TARGET_FO.MAX) {
            return GoalType.MAX;
        }
        return GoalType.MIN;
    }

    private void logAccuracy(double meanError, double maxError, boolean feasibleOnly) {
        if (feasibleOnly) {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg7bis"));
        } else {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg7"));
        }
        logger.log(Level.INFO, "---------------------------------------------");
        if (feasibleOnly) {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8bis"));
        } else {
            logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8"));
        }
        logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8b"));
        logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8c"));
        logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8d") + meanError);
        logger.log(Level.INFO, RB.getString("it.ssc.pl.milp.LP.msg8e") + maxError);
        logger.log(Level.INFO, "---------------------------------------------");

        meta.put("averageError", meanError);
        meta.put("maxError", maxError);
    }

    private void logDiagnostics(LpSolver.LpOutcome outcome) {
        SolverStats st = outcome.stats;
        double lpMs = st.lpTimeNanos.get() / 1_000_000.0;
        double preMs = st.presolveTimeNanos.get() / 1_000_000.0;
        String msg = String.format(
                "LP2 Stats -> LP solves: %d | Simplex iters: %d | LP time: %.2f ms | "
                        + "Presolve: %dx%d -> %dx%d (fixed=%d, tight=%d, %.2f ms) | Scaling: %s",
                st.lpSolves.get(),
                st.simplexIterations.get(),
                lpMs,
                st.presolveRowsBefore, st.presolveColsBefore,
                st.presolveRowsAfter, st.presolveColsAfter,
                st.presolveFixedVars, st.presolveBoundTightenings, preMs,
                outcome.scaled ? "Ruiz" : "none");
        logger.log(SscLevel.INFO, msg);
    }

    private static MipModel buildCanonicalLpModel(PLProblem pl) {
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
            varType[j] = MipModel.VAR_CONTINUOUS;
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

        return new MipModel(
                n, m, maximize, obj, 0.0, lb, ub, varType,
                isSemi, semiLb, semiUb, varNames,
                rowCols, rowVals, rowLhs, rowRhs,
                Collections.<MipModel.SosConstraint>emptyList());
    }
}
