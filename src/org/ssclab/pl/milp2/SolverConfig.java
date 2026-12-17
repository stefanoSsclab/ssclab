package org.ssclab.pl.milp2;

import org.ssclab.pl.milp.Epsilons;

/**
 * Configuration parameters and numerical tolerances for the MILP2 Branch-and-Cut solver.
 */
public final class SolverConfig {

    public final double primalTol;
    public final double dualTol;
    public final double intTol;
    public final double feasCheckTol;
    public final double pivotTol;
    public final double zeroTol;
    public final double zeroReducedCostTol;

    public final int numThreads;
    public final int maxSimplexes;
    public final int maxLpIterations;
    public final boolean justTakeFeasible;

    public boolean enablePresolve = true;
    public boolean enableCuts = true;
    public boolean enableHeuristics = true;
    public boolean enableStrongBranching = true;
    public boolean enableRins = true;
    public boolean enableRootProbing = true;

    public int maxCutRoundsRoot = 20;
    public int maxCutRoundsTree = 1;
    public int maxCutDepthTree = 4;
    public int maxCutsPerRoundRoot = 30;
    public int maxCutsPerRoundTree = 8;
    public double minCutEfficacyRoot = 1e-4;
    public double minCutEfficacyTree = 1e-3;
    public double maxCutParallelism = 0.90;

    public int reliabilityThreshold = 4;
    public int strongBranchCandidatesRoot = 8;
    public int strongBranchCandidatesTree = 4;
    public int strongBranchIterLimit = 50;
    public int maxPlungeDepth = 24;

    public SolverConfig(Epsilons epsilons, int numThreads, int maxSimplexes, int maxLpIterations, boolean justTakeFeasible) {
        double eps = (epsilons != null && epsilons.epsilon != null) ? epsilons.epsilon.getValue() : 1e-10;
        double ieps = (epsilons != null && epsilons.iepsilon != null) ? epsilons.iepsilon.getValue() : 1e-8;
        double ceps = (epsilons != null && epsilons.cepsilon != null) ? epsilons.cepsilon.getValue() : 1e-8;

        // Dual/primal simplex feasibility tolerances: tight enough for accuracy, safe against round-off
        this.primalTol = Math.max(1e-9, Math.min(1e-7, eps * 10.0));
        this.dualTol = Math.max(1e-9, Math.min(1e-7, eps * 10.0));
        this.intTol = Math.max(1e-12, ieps);
        this.feasCheckTol = Math.max(1e-6, ceps * 10.0);
        this.pivotTol = 1e-9;
        this.zeroTol = 1e-13;
        this.zeroReducedCostTol = 1e-9;

        this.numThreads = Math.max(1, numThreads);
        this.maxSimplexes = maxSimplexes;
        this.maxLpIterations = maxLpIterations;
        this.justTakeFeasible = justTakeFeasible;
    }

    private SolverConfig(SolverConfig src, int numThreads, boolean justTakeFeasible) {
        this.primalTol = src.primalTol;
        this.dualTol = src.dualTol;
        this.intTol = src.intTol;
        this.feasCheckTol = src.feasCheckTol;
        this.pivotTol = src.pivotTol;
        this.zeroTol = src.zeroTol;
        this.zeroReducedCostTol = src.zeroReducedCostTol;
        this.numThreads = Math.max(1, numThreads);
        this.maxSimplexes = src.maxSimplexes;
        this.maxLpIterations = src.maxLpIterations;
        this.justTakeFeasible = justTakeFeasible;
        this.enablePresolve = src.enablePresolve;
        this.enableCuts = src.enableCuts;
        this.enableHeuristics = src.enableHeuristics;
        this.enableStrongBranching = src.enableStrongBranching;
        this.enableRins = src.enableRins;
        this.enableRootProbing = src.enableRootProbing;
    }

    SolverConfig withJustTakeFeasible(boolean justTakeFeasible) {
        return new SolverConfig(this, 1, justTakeFeasible);
    }

    SolverConfig forRinsSubMip(int subMaxSimplexes) {
        SolverConfig sub = new SolverConfig(this, 1, false);
        sub.enableCuts = false;
        sub.enableStrongBranching = false;
        sub.enableRins = false;
        sub.enableRootProbing = false;
        return new SolverConfig(sub, subMaxSimplexes);
    }

    private SolverConfig(SolverConfig src, int overrideMaxSimplexes) {
        this.primalTol = src.primalTol;
        this.dualTol = src.dualTol;
        this.intTol = src.intTol;
        this.feasCheckTol = src.feasCheckTol;
        this.pivotTol = src.pivotTol;
        this.zeroTol = src.zeroTol;
        this.zeroReducedCostTol = src.zeroReducedCostTol;
        this.numThreads = 1;
        this.maxSimplexes = overrideMaxSimplexes;
        this.maxLpIterations = Math.min(src.maxLpIterations, 50_000);
        this.justTakeFeasible = false;
        this.enablePresolve = true;
        this.enableCuts = false;
        this.enableHeuristics = true;
        this.enableStrongBranching = false;
        this.enableRins = false;
        this.enableRootProbing = false;
    }
}
