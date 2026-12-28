package org.ssclab.pl.milp2;

import org.ssclab.pl.milp.StrategyProfile;

/**
 * Pure-Java Gaussian Naive Bayes strategy selector (zero runtime ML dependencies).
 * Generated automatically by scripts/train_bayesian_selector.py
 * (mode=soft, var_smoothing=0.50, temp=0.20, trained_instances=87, confidence_threshold=0.8500).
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
    public static final double CONFIDENCE_THRESHOLD = 0.8500;

    public static final StrategyProfile[] CLASSES = {
        StrategyProfile.BALANCED,
        StrategyProfile.CUTS_HEAVY,
        StrategyProfile.PRIMAL_HEURISTIC,
        StrategyProfile.FAST_BRANCH,
        StrategyProfile.STRONG_BRANCH_DEEP
    };

    private static final double MIN_VARIANCE = 1e-4;
    private static final double HALF_LOG_2PI = 0.5 * Math.log(2.0 * Math.PI);

    public static final double[] FEATURE_MEANS = { 6.01553821, 5.00776671, 0.11025302, 2.62987354, 0.06028001, 0.10594915, 0.62497025, 0.07592156, 0.32886511, 0.29573439, 2.69499011, 0.11093139, 0.74146690, 0.24006841, 0.24644232, 0.83783101, 0.19519549, 0.54022989 };
    public static final double[] FEATURE_STDS = { 1.32985475, 1.24401900, 0.21194758, 1.32099102, 0.10048248, 0.17938249, 0.34860457, 0.19638874, 0.36003731, 0.40305396, 1.98246611, 0.18570927, 1.01233953, 0.23863682, 0.09184032, 0.43171083, 0.26411176, 0.49837893 };
    public static final double[] CLASS_LOG_PRIORS = { -1.76979236, -1.28083003, -1.61921402, -1.45921952, -2.10905068 };

    public static final double[][] CLASS_MEANS =
    {
        { -0.12417741, -0.13603421, 0.03374378, -0.03800330, -0.18307231, -0.10828575, -0.10718552, 0.02155304, -0.13305742, -0.05195890, 0.17818197, -0.20089913, 0.00649642, -0.08849244, 0.21746506, 0.16469262, 0.22890335, 0.11473785 },
        { 0.00393428, -0.51479774, 0.13611397, 0.45619588, -0.37165572, 0.28725869, 0.01999527, 0.54431157, -0.66669628, -0.44466903, 0.46064726, -0.41292493, -0.38692564, -0.04817157, -0.66585240, 0.69581203, -0.48704178, -0.12945720 },
        { -0.12718287, -0.04758558, -0.03209991, -0.12420930, 0.32246683, 0.09783524, 0.11456318, 0.16736325, -0.04288302, -0.10900469, 0.11950088, 0.08375608, -0.10679572, -0.15330991, 0.09023703, -0.06248569, 0.52464524, -0.07588682 },
        { 0.06218255, -0.08502752, -0.19065367, 0.03081585, -0.10934400, -0.26711157, 0.32283124, -0.16299071, 0.29503418, 0.33973745, -0.34158646, -0.19633755, 0.38039259, -0.24439000, 0.19384101, 0.22949462, 0.09444023, 0.38581854 },
        { -0.04905384, 0.04947683, 0.02933235, -0.03040012, -0.12062834, -0.05344481, 0.06609787, 0.27578692, -0.01201760, 0.00766592, 0.03078212, -0.09678206, -0.00118555, 0.00141010, -0.03800790, -0.00448976, 0.42250201, 0.00148968 }
    };

    public static final double[][] CLASS_VARS =
    {
        { 1.30522464, 1.56059770, 1.46623729, 1.35632354, 0.88505652, 1.35821573, 1.60448858, 1.51673551, 1.55629799, 1.46424557, 1.85218508, 1.22620747, 1.43912967, 1.30663291, 2.14190848, 1.42375989, 1.93481997, 1.46831161 },
        { 1.36132660, 0.92070285, 1.35847202, 1.72927598, 0.81481176, 2.31438261, 1.43642251, 1.80625773, 0.92607230, 0.87920390, 1.74507080, 0.90875050, 0.89467748, 1.16718319, 1.63731285, 2.26567886, 0.87439579, 1.50414079 },
        { 1.16191793, 1.33544404, 1.50497287, 1.13481441, 2.45176372, 1.44459112, 1.35530137, 1.80540781, 1.30184191, 1.28543406, 1.43979318, 1.52275875, 1.30143893, 1.21533520, 1.35321371, 1.19375203, 2.38200190, 1.50649258 },
        { 1.14982975, 1.16024118, 0.97033729, 1.01705436, 1.35100501, 0.97142817, 1.37340699, 0.95298412, 1.52931493, 1.42168427, 1.23366902, 1.26205888, 1.52233274, 1.19798182, 1.10852843, 1.49036686, 1.30252556, 1.28885637 },
        { 1.37502987, 1.51762282, 1.46215707, 1.33252994, 1.24431453, 1.47702783, 1.46571994, 2.12428077, 1.43473311, 1.31642650, 1.34369488, 1.34192995, 1.33155487, 1.44090401, 1.40351797, 1.59772747, 2.23177221, 1.49975728 }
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
