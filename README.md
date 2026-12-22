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
- **Rich Modeling Capabilities**: Continuous, integer, binary, semi-continuous (`sec`), semi-integer variables, and all 8 **Special Ordered Sets (`SOS1` / `SOS2`)** variants.
- **Exact LP Dual Solutions**: Full original-space dual recovery — shadow prices, reduced costs, dual constraints, and strong duality via `DualSolution`.
- **6 Input Formats + Structured JSON Output**:
  - **Algebraic Text** (double inequalities `a <= expr <= b`, bracketed expressions `[...]`, inline bounds, wildcards `x*` / `ALL`)
  - **MPS** (fixed & free-field, `OBJSENSE`, `RANGES`, `BOUNDS`, `INTORG`/`INTEND`, `SOS`)
  - **Programmatic Matrix API** (`LinearObjectiveFunction`, `Constraint`, `ListConstraints`)
  - **JSON** (`JsonProblem` input & `JsonSolution` output with optional metadata, bounds, constraints, relaxed and dual solutions)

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

### 3. Solving a Standard `.mps` File (MIPLIB) with Multi-Threading

```java
import java.nio.file.Paths;
import org.ssclab.pl.milp.*;
import org.ssclab.pl.milp.FormatTypeInput.FormatType;
import org.ssclab.pl.milp.util.MILPThreadsNumber;

public class MpsExample {
    public static void main(String[] args) throws Exception {
        MILP milp = new MILP(Paths.get("problem.mps"), FormatType.MPS)
                .setThreadsNumber(MILPThreadsNumber.N_8); // or AUTO / setThreadsNumber(8)

        SolutionType status = milp.resolve();

        if (status == SolutionType.OPTIMAL) {
            System.out.println("Optimal value: " + milp.getSolution().getOptimumValue());
        } else {
            System.out.println("Status: " + status);
        }
    }
}
```

### 4. Programmatic Matrix Format with `SOS2`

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
