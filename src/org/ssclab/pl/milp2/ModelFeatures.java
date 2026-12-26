package org.ssclab.pl.milp2;

import java.util.Arrays;
import java.util.Locale;

/**
 * Immutable container for the 18 scale-invariant structural and Root-LP features
 * extracted immediately after Presolve and presolved Root LP optimization.
 */
public final class ModelFeatures {

    public static final int NUM_FEATURES = 18;

    public static final String[] NAMES = {
        "log_num_vars",
        "log_num_rows",
        "density",
        "log_avg_row_len",
        "presolve_var_reduction",
        "presolve_row_reduction",
        "frac_binary",
        "frac_general_int",
        "frac_equality_rows",
        "frac_set_constraint_rows",
        "log_coeff_dynamic_range",
        "vub_density",
        "log_conflict_density",
        "frac_int_vars_fractional",
        "mean_fractionality",
        "log_root_lp_iter_per_row",
        "dual_degeneracy_proxy",
        "pure_integer_obj"
    };

    private final double[] values;

    public ModelFeatures(double[] values) {
        if (values == null || values.length != NUM_FEATURES) {
            throw new IllegalArgumentException(
                    "Expected exactly " + NUM_FEATURES + " features, got "
                            + (values == null ? "null" : values.length));
        }
        double[] copy = new double[NUM_FEATURES];
        for (int i = 0; i < NUM_FEATURES; i++) {
            double v = values[i];
            copy[i] = (Double.isNaN(v) || Double.isInfinite(v)) ? 0.0 : v;
        }
        this.values = copy;
    }

    public double get(int idx) {
        return values[idx];
    }

    public double[] toArray() {
        return Arrays.copyOf(values, NUM_FEATURES);
    }

    public String toCsvRow() {
        StringBuilder sb = new StringBuilder(NUM_FEATURES * 12);
        for (int i = 0; i < NUM_FEATURES; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.US, "%.6f", values[i]));
        }
        return sb.toString();
    }

    public static String csvHeader() {
        return String.join(",", NAMES);
    }

    public static String[] getNamesCopy() {
        return Arrays.copyOf(NAMES, NUM_FEATURES);
    }
}
