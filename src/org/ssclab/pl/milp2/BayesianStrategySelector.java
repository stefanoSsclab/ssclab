package org.ssclab.pl.milp2;

import org.ssclab.pl.milp.StrategyProfile;

/**
 * Pure-Java Gaussian Naive Bayes strategy selector (zero runtime ML dependencies).
 * Generated automatically by scripts/train_bayesian_selector.py
 * (mode=soft, trained_instances=102, confidence_threshold=0.6200).
 */
public final class BayesianStrategySelector {

    public static final class SelectionResult {
        public final StrategyProfile profile;
        public final double confidence;
        public final boolean fellBackToBalanced;

        public SelectionResult(StrategyProfile profile, double confidence, boolean fellBackToBalanced) {
            this.profile = profile;
            this.confidence = confidence;
            this.fellBackToBalanced = fellBackToBalanced;
        }
    }

    public static final boolean MODEL_TRAINED = true;
    public static final double CONFIDENCE_THRESHOLD = 0.6200;

    public static final StrategyProfile[] CLASSES = {
        StrategyProfile.BALANCED,
        StrategyProfile.CUTS_HEAVY,
        StrategyProfile.PRIMAL_HEURISTIC,
        StrategyProfile.FAST_BRANCH,
        StrategyProfile.STRONG_BRANCH_DEEP
    };

    private static final double MIN_VARIANCE = 1e-4;
    private static final double HALF_LOG_2PI = 0.5 * Math.log(2.0 * Math.PI);

    public static final double[] FEATURE_MEANS = { 5.99983965, 5.10302019, 0.14768124, 2.67646817, 0.04005029, 0.08464895, 0.58121164, 0.11702908, 0.33701936, 0.26524100, 2.64809822, 0.08955646, 0.67121605, 0.27156698, 0.25449355, 0.81889069, 0.21259247, 0.45098039 };
    public static final double[] FEATURE_STDS = { 1.33969017, 1.27314789, 0.26738225, 1.30976045, 0.08217606, 0.17495089, 0.36153886, 0.26521672, 0.37953207, 0.38586546, 1.88013641, 0.17578511, 0.98392850, 0.26474692, 0.09058236, 0.43538559, 0.28892045, 0.49759128 };
    public static final double[] CLASS_LOG_PRIORS = { -1.64235258, -1.56600121, -1.59331504, -1.66610623, -1.58296735 };

    public static final double[][] CLASS_MEANS =
    {
        { -0.02427469, -0.04864507, 0.20749520, 0.14340807, -0.15394980, 0.14348327, -0.12804954, 0.21077707, -0.23885269, -0.23170672, 0.01444746, 0.00561428, -0.13024588, 0.31614203, -0.18871927, 0.19167577, -0.19755547, -0.17755379 },
        { -0.05309722, -0.18577819, 0.28477787, 0.40147115, -0.18808801, 0.69667418, -0.07295117, 0.39875684, -0.33188239, -0.30010823, 0.11788595, -0.07911301, -0.30593479, 0.16556776, -0.16803519, 0.20847804, -0.31180896, -0.24879850 },
        { 0.08644300, 0.20697508, -0.18732742, -0.25398666, -0.08470388, -0.09525975, -0.23400926, 0.18561360, 0.22594786, -0.16239071, 0.18065848, 0.17201561, -0.13524692, 0.34856332, 0.01290947, -0.04155847, 0.27198177, -0.17238028 },
        { 0.01371341, 0.26762772, -0.22452531, -0.23996296, 0.37792734, -0.13429843, -0.05777592, 0.08680349, -0.00218934, 0.05733458, 0.13704380, -0.13989620, -0.02252555, 0.05097920, -0.18265483, -0.12579323, 0.63952958, 0.16699179 },
        { -0.06185315, 0.08585133, -0.07558269, -0.14818746, -0.17679808, 0.08743452, -0.09588784, 0.21238178, -0.03484013, -0.16737889, -0.19455531, -0.06805046, -0.17201823, 0.29684941, 0.23448177, -0.17350229, 0.24493932, -0.03477577 }
    };

    public static final double[][] CLASS_VARS =
    {
        { 1.15110223, 1.17763438, 1.61054460, 1.40506967, 0.83471881, 1.74223505, 1.29234486, 1.73424782, 0.96434292, 0.99158887, 0.92080203, 1.14696842, 1.19840518, 1.78733110, 1.05793747, 1.45421422, 0.98836493, 1.23349166 },
        { 0.84764161, 1.06165271, 1.31903279, 1.45275784, 0.84089355, 2.76938165, 1.09230123, 1.57831871, 1.00040454, 0.87038105, 0.78126321, 1.07329027, 0.91159594, 1.37875563, 1.12194348, 1.18881890, 1.04382385, 1.18907914 },
        { 0.93526256, 1.04993268, 0.99181517, 1.16907512, 1.04679832, 1.03438549, 1.10232064, 1.47470678, 1.13826050, 1.08564593, 1.14353085, 1.21085868, 1.05170738, 1.80799356, 1.28661386, 1.12996848, 1.67426924, 1.23632136 },
        { 1.08643520, 1.15211198, 0.91422543, 0.91584684, 1.62395750, 0.86388806, 1.36691034, 1.44934502, 1.21195285, 1.15985842, 1.50282938, 1.00321011, 1.18588341, 1.09279200, 1.13068838, 1.10718395, 1.94629822, 1.30501573 },
        { 0.96360476, 1.07617421, 1.03173775, 1.30931217, 0.76443412, 1.55179226, 1.00739480, 1.24762706, 1.31971874, 0.96856174, 1.16425308, 1.08530129, 0.95659737, 1.58664271, 1.37789382, 1.35986896, 1.62721971, 1.29193886 }
    };

    private BayesianStrategySelector() {
    }

    public static SelectionResult select(ModelFeatures features) {
        if (!MODEL_TRAINED || features == null) {
            return new SelectionResult(StrategyProfile.BALANCED, 1.0, true);
        }

        int numClasses = CLASSES.length;
        int numFeatures = ModelFeatures.NUM_FEATURES;
        double[] z = new double[numFeatures];
        for (int j = 0; j < numFeatures; j++) {
            double std = FEATURE_STDS[j];
            if (!Double.isFinite(std) || std <= 1e-12) {
                std = 1.0;
            }
            double val = (features.get(j) - FEATURE_MEANS[j]) / std;
            if (!Double.isFinite(val)) {
                val = 0.0;
            } else if (val > 8.0) {
                val = 8.0;
            } else if (val < -8.0) {
                val = -8.0;
            }
            z[j] = val;
        }

        double[] logPost = new double[numClasses];
        double maxLogPost = Double.NEGATIVE_INFINITY;
        for (int c = 0; c < numClasses; c++) {
            double lp = CLASS_LOG_PRIORS[c];
            double[] means = CLASS_MEANS[c];
            double[] vars = CLASS_VARS[c];
            for (int j = 0; j < numFeatures; j++) {
                double var = Math.max(MIN_VARIANCE, vars[j]);
                double diff = z[j] - means[j];
                lp -= HALF_LOG_2PI + 0.5 * Math.log(var) + 0.5 * (diff * diff) / var;
            }
            if (!Double.isFinite(lp)) {
                lp = -1e12;
            }
            logPost[c] = lp;
            if (lp > maxLogPost) {
                maxLogPost = lp;
            }
        }

        double sumExp = 0.0;
        int bestIdx = 0;
        for (int c = 0; c < numClasses; c++) {
            sumExp += Math.exp(logPost[c] - maxLogPost);
            if (logPost[c] > logPost[bestIdx]) {
                bestIdx = c;
            }
        }
        double logNorm = maxLogPost + Math.log(Math.max(sumExp, 1e-300));
        double bestProb = Math.exp(logPost[bestIdx] - logNorm);
        if (!Double.isFinite(bestProb)) {
            return new SelectionResult(StrategyProfile.BALANCED, 0.0, true);
        }
        if (bestProb < CONFIDENCE_THRESHOLD) {
            return new SelectionResult(StrategyProfile.BALANCED, bestProb, true);
        }
        return new SelectionResult(CLASSES[bestIdx], bestProb, false);
    }
}
