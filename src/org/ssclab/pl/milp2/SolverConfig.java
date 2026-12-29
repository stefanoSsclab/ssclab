package org.ssclab.pl.milp2;

import org.ssclab.pl.milp.Epsilons;
import org.ssclab.pl.milp.StrategyProfile;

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

    public StrategyProfile strategyProfile = StrategyProfile.AUTO;
    public boolean enableDynamicAdaptation = true;
    public boolean extractFeatures = false;
    public boolean isSubMip = false;

    public double rootCutSoftCapScale = 1.0;
    public int maxHardRootCuts = 600;
    public int rinsFirstNode = 250;
    public int rinsBackoffFactor = 4;
    public int rootDivingMaxDepth = 35;
    public int baseEstimatePeriod = 5;
    public int roundingInitialMaskNoInc = 3;
    public int roundingInitialMaskWithInc = 7;

    /**
     * Applies algorithmic parameters for the given {@link StrategyProfile}.
     * Never modifies numerical tolerances, thread count, simplex/iteration limits,
     * feasibility mode, or the dynamic adaptation flag.
     */
    public void applyProfile(StrategyProfile profile) {
        if (profile == null || profile == StrategyProfile.AUTO || this.isSubMip) {
            return;
        }
        switch (profile) {
            case BALANCED:
                this.maxCutRoundsRoot = 20;
                this.maxCutsPerRoundRoot = 30;
                this.minCutEfficacyRoot = 1e-4;
                this.rootCutSoftCapScale = 1.0;
                this.maxHardRootCuts = 600;
                this.maxCutRoundsTree = 1;
                this.maxCutDepthTree = 4;
                this.maxCutsPerRoundTree = 8;
                this.minCutEfficacyTree = 1e-3;
                this.enableRootProbing = true;
                this.reliabilityThreshold = 4;
                this.strongBranchCandidatesRoot = 8;
                this.strongBranchCandidatesTree = 4;
                this.strongBranchIterLimit = 50;
                this.maxPlungeDepth = 24;
                this.rinsFirstNode = 250;
                this.rinsBackoffFactor = 4;
                this.rootDivingMaxDepth = 35;
                this.baseEstimatePeriod = 5;
                this.roundingInitialMaskNoInc = 3;
                this.roundingInitialMaskWithInc = 7;
                break;
            case CUTS_HEAVY:
                this.maxCutRoundsRoot = 35;
                this.maxCutsPerRoundRoot = 45;
                this.minCutEfficacyRoot = 5e-5;
                this.rootCutSoftCapScale = 1.5;
                this.maxHardRootCuts = 800;
                this.maxCutRoundsTree = 2;
                this.maxCutDepthTree = 7;
                this.maxCutsPerRoundTree = 12;
                this.minCutEfficacyTree = 5e-4;
                this.enableRootProbing = true;
                this.reliabilityThreshold = 4;
                this.strongBranchCandidatesRoot = 8;
                this.strongBranchCandidatesTree = 4;
                this.strongBranchIterLimit = 50;
                this.maxPlungeDepth = 20;
                this.rinsFirstNode = 300;
                this.rinsBackoffFactor = 4;
                this.rootDivingMaxDepth = 35;
                this.baseEstimatePeriod = 8;
                this.roundingInitialMaskNoInc = 3;
                this.roundingInitialMaskWithInc = 7;
                break;
            case PRIMAL_HEURISTIC:
                this.maxCutRoundsRoot = 12;
                this.maxCutsPerRoundRoot = 25;
                this.minCutEfficacyRoot = 2e-4;
                this.rootCutSoftCapScale = 0.8;
                this.maxHardRootCuts = 500;
                this.maxCutRoundsTree = 1;
                this.maxCutDepthTree = 2;
                this.maxCutsPerRoundTree = 6;
                this.minCutEfficacyTree = 2e-3;
                this.enableRootProbing = true;
                this.reliabilityThreshold = 3;
                this.strongBranchCandidatesRoot = 6;
                this.strongBranchCandidatesTree = 3;
                this.strongBranchIterLimit = 40;
                this.maxPlungeDepth = 36;
                this.rinsFirstNode = 100;
                this.rinsBackoffFactor = 3;
                this.rootDivingMaxDepth = 60;
                this.baseEstimatePeriod = 2;
                this.roundingInitialMaskNoInc = 1;
                this.roundingInitialMaskWithInc = 3;
                break;
            case FAST_BRANCH:
                this.maxCutRoundsRoot = 6;
                this.maxCutsPerRoundRoot = 15;
                this.minCutEfficacyRoot = 5e-4;
                this.rootCutSoftCapScale = 0.5;
                this.maxHardRootCuts = 300;
                this.maxCutRoundsTree = 0;
                this.maxCutDepthTree = 0;
                this.maxCutsPerRoundTree = 4;
                this.minCutEfficacyTree = 2e-3;
                this.enableRootProbing = false;
                this.reliabilityThreshold = 2;
                this.strongBranchCandidatesRoot = 4;
                this.strongBranchCandidatesTree = 2;
                this.strongBranchIterLimit = 25;
                this.maxPlungeDepth = 32;
                this.rinsFirstNode = 500;
                this.rinsBackoffFactor = 4;
                this.rootDivingMaxDepth = 25;
                this.baseEstimatePeriod = 5;
                this.roundingInitialMaskNoInc = 3;
                this.roundingInitialMaskWithInc = 7;
                break;
            case STRONG_BRANCH_DEEP:
                this.maxCutRoundsRoot = 20;
                this.maxCutsPerRoundRoot = 30;
                this.minCutEfficacyRoot = 1e-4;
                this.rootCutSoftCapScale = 1.0;
                this.maxHardRootCuts = 600;
                this.maxCutRoundsTree = 1;
                this.maxCutDepthTree = 4;
                this.maxCutsPerRoundTree = 8;
                this.minCutEfficacyTree = 1e-3;
                this.enableRootProbing = true;
                this.reliabilityThreshold = 8;
                this.strongBranchCandidatesRoot = 14;
                this.strongBranchCandidatesTree = 6;
                this.strongBranchIterLimit = 80;
                this.maxPlungeDepth = 16;
                this.rinsFirstNode = 250;
                this.rinsBackoffFactor = 4;
                this.rootDivingMaxDepth = 35;
                this.baseEstimatePeriod = 6;
                this.roundingInitialMaskNoInc = 3;
                this.roundingInitialMaskWithInc = 7;
                break;
            default:
                break;
        }
    }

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
        this.maxCutRoundsRoot = src.maxCutRoundsRoot;
        this.maxCutRoundsTree = src.maxCutRoundsTree;
        this.maxCutDepthTree = src.maxCutDepthTree;
        this.maxCutsPerRoundRoot = src.maxCutsPerRoundRoot;
        this.maxCutsPerRoundTree = src.maxCutsPerRoundTree;
        this.minCutEfficacyRoot = src.minCutEfficacyRoot;
        this.minCutEfficacyTree = src.minCutEfficacyTree;
        this.maxCutParallelism = src.maxCutParallelism;
        this.reliabilityThreshold = src.reliabilityThreshold;
        this.strongBranchCandidatesRoot = src.strongBranchCandidatesRoot;
        this.strongBranchCandidatesTree = src.strongBranchCandidatesTree;
        this.strongBranchIterLimit = src.strongBranchIterLimit;
        this.maxPlungeDepth = src.maxPlungeDepth;
        this.strategyProfile = src.strategyProfile;
        this.enableDynamicAdaptation = src.enableDynamicAdaptation;
        this.extractFeatures = src.extractFeatures;
        this.isSubMip = src.isSubMip;
        this.rootCutSoftCapScale = src.rootCutSoftCapScale;
        this.maxHardRootCuts = src.maxHardRootCuts;
        this.rinsFirstNode = src.rinsFirstNode;
        this.rinsBackoffFactor = src.rinsBackoffFactor;
        this.rootDivingMaxDepth = src.rootDivingMaxDepth;
        this.baseEstimatePeriod = src.baseEstimatePeriod;
        this.roundingInitialMaskNoInc = src.roundingInitialMaskNoInc;
        this.roundingInitialMaskWithInc = src.roundingInitialMaskWithInc;
    }

    SolverConfig withJustTakeFeasible(boolean justTakeFeasible) {
        return new SolverConfig(this, 1, justTakeFeasible);
    }

    SolverConfig forRinsSubMip(int subMaxSimplexes) {
        return new SolverConfig(this, subMaxSimplexes);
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
        this.strategyProfile = StrategyProfile.BALANCED;
        this.enableDynamicAdaptation = false;
        this.extractFeatures = false;
        this.isSubMip = true;
    }
}
