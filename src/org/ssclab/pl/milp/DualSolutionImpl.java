package org.ssclab.pl.milp;

import java.util.ArrayList;
import java.util.Arrays;

import org.ssclab.pl.milp.ObjectiveFunction.TARGET_FO;
import org.ssclab.pl.milp.Variable.TYPE_VAR;
import org.ssclab.pl.milp.simplex.SimplexException;

/**
 * Package-private implementation of {@link DualSolution} in the coordinate space
 * of the original primal LP formulation.
 */
final class DualSolutionImpl implements DualSolution {

    private final SolutionType typeSolution;
    private final PLProblem originalProblem;
    private final Var[] dualVariables;
    private final double[] shadowPrices;
    private final double[] reducedCosts;
    private final String[] primalVarNames;
    private final double dualOptimumValue;

    DualSolutionImpl(
            SolutionType typeSolution,
            PLProblem originalProblem,
            double[] primalValues,
            double[] shadowPrices,
            double[] reducedCosts) {

        this.typeSolution = typeSolution;
        this.originalProblem = originalProblem;

        ArrayList<InternalConstraint> listCons = originalProblem.getListConstraint();
        int m = listCons.size();
        Var[] origVars = originalProblem.getVariables();
        int n = origVars.length;
        boolean maximize = (originalProblem.getTarget_fo() == TARGET_FO.MAX);

        this.shadowPrices = new double[m];
        this.dualVariables = new Var[m];
        double bDotY = 0.0;

        for (int i = 0; i < m; i++) {
            InternalConstraint ic = listCons.get(i);
            double yi = (shadowPrices != null && i < shadowPrices.length) ? shadowPrices[i] : 0.0;
            if (yi == -0.0) {
                yi = 0.0;
            }
            this.shadowPrices[i] = yi;
            bDotY += ic.getBi() * yi;

            Var dv = new Var();
            String name = ic.getName();
            if (name == null || name.isEmpty()) {
                name = "constraint" + (i + 1);
            }
            dv.setName(name);
            dv.setType(TYPE_VAR.REAL);
            dv.setValue(yi);

            InternalConstraint.TYPE_CONSTR t = ic.getType();
            try {
                if (t == InternalConstraint.TYPE_CONSTR.LE) {
                    if (maximize) {
                        dv.setLower(0.0);
                        dv.setUpper(Double.POSITIVE_INFINITY);
                    } else {
                        dv.setLower(Double.NEGATIVE_INFINITY);
                        dv.setUpper(0.0);
                    }
                } else if (t == InternalConstraint.TYPE_CONSTR.GE) {
                    if (maximize) {
                        dv.setLower(Double.NEGATIVE_INFINITY);
                        dv.setUpper(0.0);
                    } else {
                        dv.setLower(0.0);
                        dv.setUpper(Double.POSITIVE_INFINITY);
                    }
                } else {
                    dv.setLower(Double.NEGATIVE_INFINITY);
                    dv.setUpper(Double.POSITIVE_INFINITY);
                }
                dv.configureFree();
            } catch (LPException ignored) {
                // Bounds are always mathematically valid (lower <= upper)
            }
            this.dualVariables[i] = dv;
        }

        this.reducedCosts = new double[n];
        this.primalVarNames = new String[n];
        double rDotX = 0.0;
        for (int j = 0; j < n; j++) {
            double rj = (reducedCosts != null && j < reducedCosts.length) ? reducedCosts[j] : 0.0;
            if (rj == -0.0) {
                rj = 0.0;
            }
            this.reducedCosts[j] = rj;
            this.primalVarNames[j] = origVars[j].getName();
            double xj = (primalValues != null && j < primalValues.length) ? primalValues[j] : 0.0;
            rDotX += rj * xj;
        }

        double totalDualObj = bDotY + rDotX;
        this.dualOptimumValue = (totalDualObj == -0.0) ? 0.0 : totalDualObj;
    }

    @Override
    public Variable[] getVariables() {
        return this.dualVariables;
    }

    @Override
    public double[] getValuesSolution() {
        return getShadowPrices();
    }

    @Override
    public double getOptimumValue() {
        return this.dualOptimumValue;
    }

    @Override
    public double getValue() {
        return this.dualOptimumValue;
    }

    @Override
    public SolutionType getTypeSolution() {
        return this.typeSolution;
    }

    @Override
    public SolutionConstraint[] getSolutionConstraint() {
        Var[] origVars = originalProblem.getVariables();
        int n = origVars.length;
        ArrayList<InternalConstraint> listCons = originalProblem.getListConstraint();
        int m = listCons.size();
        ObjectiveFunctionImpl fo = originalProblem.getObjFunction();
        boolean maximize = (originalProblem.getTarget_fo() == TARGET_FO.MAX);

        SolutionConstraintImpl[] dualCons = new SolutionConstraintImpl[n];
        for (int j = 0; j < n; j++) {
            double[] colAj = new double[m];
            for (int i = 0; i < m; i++) {
                double[] ai = listCons.get(i).getAi();
                colAj[i] = (j < ai.length) ? ai[j] : 0.0;
            }
            double cj = fo.getCj(j);
            Var pv = origVars[j];
            boolean finLb = !Double.isInfinite(pv.getLower());
            boolean finUb = !Double.isInfinite(pv.getUpper());

            ConsType rel;
            if (!finLb && !finUb) {
                rel = ConsType.EQ;
            } else if (finLb && !finUb) {
                rel = maximize ? ConsType.GE : ConsType.LE;
            } else if (!finLb && finUb) {
                rel = maximize ? ConsType.LE : ConsType.GE;
            } else {
                // Both lower and upper bounds are finite: a_j^T y + r_j = c_j
                rel = ConsType.EQ;
            }

            SolutionConstraintImpl sc = new SolutionConstraintImpl(colAj, cj, rel, this.dualVariables);
            sc.setName(pv.getName());
            dualCons[j] = sc;
        }
        return dualCons;
    }

    @Override
    public double[] getShadowPrices() {
        return Arrays.copyOf(this.shadowPrices, this.shadowPrices.length);
    }

    @Override
    public double getShadowPrice(String constraintName) throws SimplexException {
        if (constraintName != null) {
            for (int i = 0; i < this.dualVariables.length; i++) {
                if (constraintName.equals(this.dualVariables[i].getName())) {
                    return this.shadowPrices[i];
                }
            }
        }
        throw new SimplexException("Constraint not found in dual solution: " + constraintName);
    }

    @Override
    public double[] getReducedCosts() {
        return Arrays.copyOf(this.reducedCosts, this.reducedCosts.length);
    }

    @Override
    public double getReducedCost(String varName) throws SimplexException {
        if (varName != null) {
            for (int j = 0; j < this.primalVarNames.length; j++) {
                if (varName.equals(this.primalVarNames[j])) {
                    return this.reducedCosts[j];
                }
            }
        }
        throw new SimplexException("Variable not found in dual solution: " + varName);
    }

    String[] getPrimalVariableNames() {
        return this.primalVarNames;
    }
}
