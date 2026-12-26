# SSC-LP (`org.ssclab:SSC-LP`)

[![Maven Central](https://img.shields.io/maven-central/v/org.ssclab/SSC-LP.svg)](https://central.sonatype.com/artifact/org.ssclab/SSC-LP)
[![Java](https://img.shields.io/badge/Java-17%2B-orange.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache%202.0%20%2F%20GPLv3-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

**SSC-LP** (*Software for the Calculation of the Simplex*) is a pure-Java, open-source optimization library for **Linear Programming (LP)** and **Mixed-Integer Linear Programming (MILP)**, powered by a sparse **Revised Dual Simplex** and **Parallel Branch-and-Cut** engine.

- **Website & Documentation**: https://www.ssclab.org/en/index.html
- **Online LP/MILP Solver**: https://online.ssclab.org/SscOnline/SolverWorld
- **MIPLIB 2017 Benchmarks**: https://github.com/stefanoSsclab/ssclab-benchmark
- **Python + Cython Port (`ssc-lp`)**: https://github.com/stefanoSsclab/ssclab-python (`pip install ssc-lp`)

---

## Installation

**Requirements:** Java 17 or newer.

### Maven
```xml
<dependency>
    <groupId>org.ssclab</groupId>
    <artifactId>SSC-LP</artifactId>
    <version>5.1.5</version>
</dependency>
```

### Gradle
```groovy
implementation 'org.ssclab:SSC-LP:5.1.5'
```

---

## Key Features

- **Sparse Revised Dual Simplex LP Engine**: CSR/CSC sparse matrix storage, Markowitz Sparse LU factorization with PFI eta updates, Dual Steepest Edge (DSE) pricing, Bound-Flipping Ratio Test (BFRT) with Harris two-pass selection, automatic Ruiz equilibration scaling, and multi-level anti-cycling perturbation.
- **Parallel Branch-and-Cut MILP Solver**:
  - Automatic multi-core parallelism (`MILPThreadsNumber.AUTO` by default, or explicit thread count via `setThreadsNumber(...)`).
  - Advanced MILP presolve: FBBT, Savelsbergh bidirectional Big-M binary coefficient tightening, dual fixing, Conflict Graph and VUB extraction, and root binary probing.
  - Multi-family cutting planes: **GMI**, **MIR** and 2-row aggregated **c-MIR**, **Lifted Knapsack Cover**, **Clique**, and **Flow Cover** cuts.
  - Primal heuristics: lock-guided rounding, fractional diving, Feasibility Pump, and **RINS** (*Relaxation Induced Neighborhood Search*).
  - Reliability branching (strong branching + pseudo-costs), reduced-cost variable fixing, and memory-bounded search.
  - **Adaptive Search & Strategy Selection (`StrategyProfile.AUTO` by default)**: zero-dependency offline-trained Bayesian strategy selector (from 18 structural & Root-LP features) combined with **online dynamic Branch-and-Cut adaptation** (adaptive rounding frequency, EMA-throttled tree cuts, and gap-aware Best-Bound/Best-Estimate balance) — without ever altering numerical tolerances.
- **Rich Modeling Capabilities**: Continuous, integer, binary, semi-continuous (`sec`), semi-integer variables, and all 8 **Special Ordered Sets (`SOS1` / `SOS2`)** variants.
- **Exact LP Dual Solutions**: Full original-space dual recovery — shadow prices, reduced costs, dual constraints, and strong duality via `DualSolution`.
- **6 Input Formats + Structured JSON Output**:
  - **Algebraic Text** (double inequalities `a <= expr <= b`, bracketed expressions `[...]`, inline bounds, wildcards `x*` / `ALL`)
  - **MPS** (fixed & free-field, `OBJSENSE`, `RANGES`, `BOUNDS`, `INTORG`/`INTEND`, `SOS`)
  - **Programmatic Matrix API** (`LinearObjectiveFunction`, `Constraint`, `ListConstraints`)
  - **JSON** (`JsonProblem` input & `JsonSolution` output with optional metadata, bounds, constraints, relaxed and dual solutions)

---

## Adaptive Branch-and-Cut & Strategy Profiles (`StrategyProfile`)

Different MILP families respond very differently to cutting planes, primal heuristics, and strong branching. **SSC-LP** adapts automatically at two complementary levels — with **zero runtime ML dependencies** and **strictly untouched numerical tolerances**:

1. **Automatic Profile Selection (`StrategyProfile.AUTO`, default):**
   Right after Presolve and the presolved Root LP (before the root cut loop), SSC-LP extracts 18 scale-invariant structural and Root-LP features (problem size, sparsity, presolve reduction, binary/integer mix, equality & set-packing/covering structure, coefficient dynamic range, VUB & conflict-graph density, fractionality, LP iterations/row, and dual degeneracy). A lightweight, offline-trained **Gaussian Naive Bayes** classifier (frozen static weights in pure Java) selects the best profile, falling back safely to `BALANCED` whenever posterior confidence is below the safety threshold (`0.62`).
2. **Online Dynamic Branch-and-Cut Adaptation (`setDynamicAdaptation(true)`, default):**
   While the search tree progresses, each worker dynamically adjusts:
   - **Rounding frequency:** backs off exponentially after consecutive misses and resets immediately whenever a better incumbent is found.
   - **In-tree cutting planes:** monitors empirical cut effectiveness via an exponential moving average (EMA), throttling depth and cadence when tree cuts stop improving the dual bound or pruning nodes.
   - **Best-Bound / Best-Estimate balance:** shifts toward Best-Bound when the relative optimality gap closes (`< 2%`), shifts moderately toward Best-Estimate during sustained primal stalls, and mixes 10% Best-Bound even before the first incumbent to prove infeasibility faster.

### Available Strategy Profiles — When to Choose Each

| Profile | Algorithmic Emphasis | Best Suited For |
|---|---|---|
| **`AUTO`** *(default)* | Automatic Bayesian selection after Presolve + Root LP with safe fallback to `BALANCED` | General-purpose use and mixed/unknown MILP workloads |
| **`BALANCED`** | Balanced cuts, probing, reliability branching, plunging, and 20% BE / 80% BB baseline | Reproducible baseline behavior without automatic profile switching |
| **`CUTS_HEAVY`** | Aggressive root & tree cuts (more rounds, larger cut budget, deeper tree separation) + stronger Best-Bound bias | Network design, fixed-charge/flow, Big-M, and general-integer models with wide LP-relaxation gaps |
| **`PRIMAL_HEURISTIC`** | Deeper root diving, more frequent rounding & RINS, deeper plunging, and stronger Best-Estimate bias | Equality-heavy models, scheduling/timetabling, feasibility-hard instances, or `justTakeFeasible` runs |
| **`FAST_BRANCH`** | Minimal root cuts, no tree cuts or root probing, compact strong branching, longer plunges | Low-fractionality Root LPs, sparse set-packing/covering models, and large instances where high node throughput wins |
| **`STRONG_BRANCH_DEEP`** | Higher pseudo-cost reliability threshold, more strong-branching candidates & iterations, shorter plunges | Hard binary combinatorial models, high dual degeneracy, and strongly fractional relaxations |

---

## Quick Examples

### 1. Linear Programming (`LP`) with Dual Solution & JSON Output

```java
import java.util.Arrays;
import org.ssclab.pl.milp.*;

public class LpExample {
    public static void main(String[] args) throws Exception {
        String problem = """
                max:  5 x1 + 4 x2
                c1:   6 x1 + 4 x2 <= 24
                c2:     x1 + 2 x2 <= 6
                c3:   - x1 +   x2 <= 1
                               x2 <= 2
                """;

        LP lp = new LP(problem);
        SolutionType status = lp.resolve();

        if (status == SolutionType.OPTIMAL) {
            Solution sol = lp.getSolution();
            DualSolution dual = lp.getDualSolution();

            System.out.println("Optimal value : " + sol.getOptimumValue());
            for (Variable v : sol.getVariables()) {
                System.out.printf("  %s = %.4f%n", v.getName(), v.getValue());
            }
            System.out.println("Shadow prices : " + Arrays.toString(dual.getShadowPrices()));
            System.out.println("Reduced costs : " + Arrays.toString(dual.getReducedCosts()));

            // Export full solution (primal + dual + metadata) as formatted JSON
            String json = lp.getSolutionAsJson(
                    SolutionDetail.INCLUDE_META,
                    SolutionDetail.INCLUDE_CONSTRAINT,
                    SolutionDetail.INCLUDE_DUAL_SOLUTION
            ).formatted(true).toString();
            System.out.println(json);
        }
    }
}
```

### 2. Mixed-Integer Linear Programming (`MILP`) from Algebraic Text

```java
import org.ssclab.pl.milp.*;

public class MilpTextExample {
    public static void main(String[] args) throws Exception {
        String problem = """
                max: 8 x1 + 11 x2 + 6 x3 + 4 x4
                c1:  5 x1 +  7 x2 + 4 x3 + 3 x4 <= 14
                bin  x1, x2, x3, x4
                """;

        MILP milp = new MILP(problem); // uses MILPThreadsNumber.AUTO by default
        SolutionType status = milp.resolve();

        if (status == SolutionType.OPTIMAL) {
            System.out.println("Integer optimum : " + milp.getSolution().getOptimumValue());
            System.out.println("LP relaxation   : " + milp.getRelaxedSolution().getOptimumValue());
            for (Variable v : milp.getSolution().getVariables()) {
                System.out.printf("  %s = %.0f%n", v.getName(), v.getValue());
            }
        }
    }
}
```

### 3. Solving a Standard `.mps` File (MIPLIB) with Multi-Threading & `AUTO` Diagnostics

```java
import java.nio.file.Paths;
import org.ssclab.pl.milp.*;
import org.ssclab.pl.milp.FormatTypeInput.FormatType;
import org.ssclab.pl.milp.util.MILPThreadsNumber;

public class MpsExample {
    public static void main(String[] args) throws Exception {
        // Uses StrategyProfile.AUTO and online dynamic adaptation by default
        MILP milp = new MILP(Paths.get("problem.mps"), FormatType.MPS)
                .setThreadsNumber(MILPThreadsNumber.N_8); // or AUTO / setThreadsNumber(8)

        SolutionType status = milp.resolve();

        if (status == SolutionType.OPTIMAL) {
            System.out.println("Optimal value    : " + milp.getSolution().getOptimumValue());
            System.out.println("Resolved profile : " + milp.getLastResolvedProfile());
            System.out.println("Nodes / Cuts     : " + milp.getLastNodesExplored()
                    + " / " + milp.getLastCutsAdded());
        } else {
            System.out.println("Status: " + status);
        }
    }
}
```

### 4. Selecting a Specific `StrategyProfile` or Static Mode Explicitly

```java
import java.nio.file.Paths;
import org.ssclab.pl.milp.*;
import org.ssclab.pl.milp.FormatTypeInput.FormatType;

public class StrategyProfileExample {
    public static void main(String[] args) throws Exception {
        // Example A: Force CUTS_HEAVY on a fixed-charge / Big-M model (with online adaptation active)
        MILP cutsMilp = new MILP(Paths.get("network_design.mps"), FormatType.MPS)
                .setStrategyProfile(StrategyProfile.CUTS_HEAVY);
        cutsMilp.resolve();

        // Example B: Feasibility-hard model — emphasize early primal solutions
        MILP primalMilp = new MILP(Paths.get("scheduling.mps"), FormatType.MPS)
                .setStrategyProfile(StrategyProfile.PRIMAL_HEURISTIC);
        primalMilp.resolve();

        // Example C: Fixed static baseline (no automatic profile selection, no online adaptation)
        MILP staticBaseline = new MILP(Paths.get("problem.mps"), FormatType.MPS)
                .setStrategyProfile(StrategyProfile.BALANCED)
                .setDynamicAdaptation(false);
        staticBaseline.resolve();
    }
}
```

### 5. Programmatic Matrix Format with `SOS2`

```java
import org.ssclab.pl.milp.*;

public class MatrixSosExample {
    public static void main(String[] args) throws Exception {
        LinearObjectiveFunction fo = new LinearObjectiveFunction(
                new double[] { 10, 1, 10 }, GoalType.MAX);

        ListConstraints lc = new ListConstraints();
        lc.add(new Constraint(new double[] { 1, 1, 1 }, ConsType.LE, 10));
        lc.add(new Constraint(new double[] { 5, 5, 5 }, ConsType.UPPER, Double.NaN));
        lc.add(new Constraint(new double[] { 3, 1, 2 }, ConsType.SOS2, Double.NaN)); // adjacency order: X2, X3, X1

        MILP milp = new MILP(fo, lc);
        if (milp.resolve() == SolutionType.OPTIMAL) {
            System.out.println("Optimal value: " + milp.getSolution().getOptimumValue()); // 100.0
        }
    }
}
```

---

## License

SSC-LP is dual-licensed under:
- **Apache License, Version 2.0** (https://www.apache.org/licenses/LICENSE-2.0)
- **GNU General Public License, Version 3** (https://www.gnu.org/licenses/gpl-3.0.en.html)
