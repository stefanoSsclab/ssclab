package org.ssclab.pl.milp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.ssclab.i18n.RB;
import org.ssclab.log.SscLogger;

/**
 * Solution implementation returned by {@link MILP2}.
 */
final class MILP2Solution implements Solution {

    private static final Logger logger = SscLogger.getLogger();

    private final Var[] variables;
    private final PLProblem originalProblem;
    private final SolutionType typeSolution;
    private final boolean isFeasibleSolution;

    MILP2Solution(SolutionType typeSolution, PLProblem originalProblem, double[] values, boolean isFeasibleSolution) {
        this.typeSolution = typeSolution;
        this.originalProblem = originalProblem;
        this.isFeasibleSolution = isFeasibleSolution;
        this.variables = originalProblem.getVariablesClone();
        for (int i = 0; i < this.variables.length && values != null && i < values.length; i++) {
            double v = values[i];
            if (v == -0.0) {
                v = 0.0;
            }
            this.variables[i].setValue(v);
        }
    }

    @Override
    public Variable[] getVariables() {
        return this.variables;
    }

    @Override
    public double getOptimumValue() {
        if (this.isFeasibleSolution) {
            logger.log(Level.WARNING, RB.getString("org.ssclab.pl.milp.SolutionImpl.msg1"));
        }
        return getValue();
    }

    @Override
    public SolutionType getTypeSolution() {
        return this.typeSolution;
    }

    @Override
    public SolutionConstraint[] getSolutionConstraint() {
        ArrayList<InternalConstraint> listConst = originalProblem.getListConstraint();
        SolutionConstraintImpl[] solConst = new SolutionConstraintImpl[listConst.size()];
        int idx = 0;
        for (InternalConstraint ic : listConst) {
            solConst[idx] = new SolutionConstraintImpl(ic.getAi(), ic.getBi(), ic.getConsType(), variables);
            String name = ic.getName();
            if (name == null) {
                name = "constraint" + (idx + 1);
            }
            solConst[idx].setName(name);
            idx++;
        }
        return solConst;
    }

    @Override
    public double getValue() {
        double z = 0.0;
        ObjectiveFunctionImpl fo = this.originalProblem.getObjFunction();
        for (int i = 0; i < variables.length; i++) {
            z += variables[i].getValue() * fo.getCj(i);
        }
        return z;
    }

    @Override
    public double[] getValuesSolution() {
        return Arrays.stream(this.variables).mapToDouble(Var::getValue).toArray();
    }
}
