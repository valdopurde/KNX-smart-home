package ee.knx.service.finetune;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Pure-Java physics-informed Bayesian Ridge Regression predicting Elutuba's daytime temperature
 * change ({@code T_23:00 - T_05:30}) from Newtonian envelope heat loss ({@code T_inside - T_outside}),
 * scheduled heating demand areas, outdoor/indoor humidity, and vertical south-facing solar radiation.
 *
 * <p>Modeling {@code ΔT = T_23:00 - T_05:30} with {@code (T_start - T_out)} directly encodes
 * Newton's Law of Cooling: natural daytime heat loss scales with the inside-to-outside temperature
 * difference (mild ~0.2–0.3 °C drop above 0 °C outside, larger losses in deep frost) while smoothly
 * converging to the apartment's real thermal parameters as daily history accumulates.
 */
final class HeatingFinetuneModel {

    static final int FEATURE_COUNT = 7;
    static final double OTHER_AREA_CENTER = 20.0;
    static final double OUTDOOR_RH_CENTER = 80.0;
    static final double INDOOR_RH_CENTER = 40.0;
    static final double DECAY_PER_DAY = 0.985;
    static final double MIN_ELUTUBA_AREA_SLOPE = 0.05; // Prevent noisy data from inverting heating direction

    // Physical priors for ΔT = T_23:00 - T_05:30:
    // [0] intercept (°C: baseline internal gains + normal Vannituba warmth over 17.5h)
    // [1] (tStartElutuba - outdoorTempC) (°C lost per °C of inside-outside delta; negative = cooling)
    // [2] elutubaArea (°C gained per °C·h of Elutuba scheduled demand)
    // [3] (otherArea - 20.0) (°C per °C·h deviation from typical Vannituba baseline)
    // [4] (outdoorRhPct - 80.0) / 100
    // [5] (indoorRh530Pct - 40.0) / 100
    // [6] solarSouthKwh (°C gained per kWh/m² on vertical south windows)
    private static final double[] PRIOR_MEAN = {
            0.35, -0.032, 0.25, 0.00, -0.08, 0.00, 0.25
    };
    private static final double[] PRIOR_LAMBDA = {
            0.25, 2.5, 2.5, 4.0, 5.0, 5.0, 3.0
    };

    record Features(
            double tStartElutuba,
            double elutubaArea,
            double otherArea,
            double outdoorTempC,
            double outdoorRhPct,
            double indoorRh530Pct,
            double solarSouthKwh
    ) {
        boolean isFinite() {
            return Double.isFinite(tStartElutuba)
                    && Double.isFinite(elutubaArea)
                    && Double.isFinite(otherArea)
                    && Double.isFinite(outdoorTempC)
                    && Double.isFinite(outdoorRhPct)
                    && Double.isFinite(indoorRh530Pct)
                    && Double.isFinite(solarSouthKwh);
        }

        double[] toVector() {
            return new double[] {
                    1.0,
                    tStartElutuba - outdoorTempC,
                    elutubaArea,
                    otherArea - OTHER_AREA_CENTER,
                    (outdoorRhPct - OUTDOOR_RH_CENTER) / 100.0,
                    (indoorRh530Pct - INDOOR_RH_CENTER) / 100.0,
                    solarSouthKwh
            };
        }
    }

    record Sample(Features features, double actualEndTempC) {}

    record FittedModel(double[] weights, int trainedDays, @Nullable Double maeC) {

        static FittedModel priorOnly() {
            return new FittedModel(PRIOR_MEAN.clone(), 0, null);
        }

        double predictDeltaTemp(Features f) {
            double[] x = f.toVector();
            double sum = 0.0;
            for (int i = 0; i < FEATURE_COUNT; i++) {
                sum += weights[i] * x[i];
            }
            return sum;
        }

        double predictEndTemp(Features f) {
            return f.tStartElutuba() + predictDeltaTemp(f);
        }

        /**
         * Algebraically solves for the required Elutuba scheduled heating area (°C·h) to reach
         * {@code targetTempC} at 23:00 given the other known 05:30 &amp; forecast features.
         */
        double solveRequiredElutubaArea(double targetTempC, Features fWithoutArea) {
            if (!Double.isFinite(targetTempC) || !fWithoutArea.isFinite()) {
                throw new IllegalArgumentException("Non-finite input to solveRequiredElutubaArea");
            }
            double[] x = fWithoutArea.toVector();
            double unheatedDeltaT = 0.0;
            for (int i = 0; i < FEATURE_COUNT; i++) {
                if (i == 2) {
                    continue;
                }
                unheatedDeltaT += weights[i] * x[i];
            }
            double desiredDeltaT = targetTempC - fWithoutArea.tStartElutuba();
            double slope = Math.max(MIN_ELUTUBA_AREA_SLOPE, weights[2]);
            double required = (desiredDeltaT - unheatedDeltaT) / slope;
            if (!Double.isFinite(required)) {
                throw new IllegalArgumentException("Non-finite required heating area");
            }
            return Math.max(0.0, required);
        }
    }

    private HeatingFinetuneModel() {}

    /**
     * Fits weighted Bayesian Ridge Regression across {@code samples} ordered chronologically
     * (oldest first, newest last).
     */
    static FittedModel fit(@Nullable List<Sample> samples) {
        if (samples == null || samples.isEmpty()) {
            return FittedModel.priorOnly();
        }
        List<Sample> finiteSamples = new java.util.ArrayList<>(samples.size());
        for (Sample s : samples) {
            if (s != null && s.features().isFinite() && Double.isFinite(s.actualEndTempC())) {
                finiteSamples.add(s);
            }
        }
        if (finiteSamples.isEmpty()) {
            return FittedModel.priorOnly();
        }

        double[][] a = new double[FEATURE_COUNT][FEATURE_COUNT];
        double[] b = new double[FEATURE_COUNT];

        // Seed normal equations with Bayesian prior: Lambda * w_prior
        for (int i = 0; i < FEATURE_COUNT; i++) {
            a[i][i] = PRIOR_LAMBDA[i];
            b[i] = PRIOR_LAMBDA[i] * PRIOR_MEAN[i];
        }

        int n = finiteSamples.size();
        for (int idx = 0; idx < n; idx++) {
            Sample s = finiteSamples.get(idx);
            double ageDays = (n - 1) - idx;
            double recencyWeight = Math.pow(DECAY_PER_DAY, ageDays);
            double[] x = s.features().toVector();
            double y = s.actualEndTempC() - s.features().tStartElutuba();
            for (int r = 0; r < FEATURE_COUNT; r++) {
                double wxr = recencyWeight * x[r];
                b[r] += wxr * y;
                for (int c = r; c < FEATURE_COUNT; c++) {
                    a[r][c] += wxr * x[c];
                }
            }
        }
        // Symmetrize lower triangle
        for (int r = 0; r < FEATURE_COUNT; r++) {
            for (int c = 0; c < r; c++) {
                a[r][c] = a[c][r];
            }
        }

        double[] w = solveLinearSystem(a, b);
        if (w == null) {
            return FittedModel.priorOnly();
        }
        if (w[2] < MIN_ELUTUBA_AREA_SLOPE) {
            // Exact KKT re-solve of the remaining 6 weights with w[2] fixed at MIN_ELUTUBA_AREA_SLOPE
            // so clamping does not leave w[0]/w[1] biased upward and under-heat Elutuba.
            double[] constrained = solveWithFixedWeight(a, b, 2, MIN_ELUTUBA_AREA_SLOPE);
            if (constrained == null) {
                return FittedModel.priorOnly();
            }
            w = constrained;
        }

        FittedModel model = new FittedModel(w, n, null);
        double absErrSum = 0.0;
        for (Sample s : finiteSamples) {
            absErrSum += Math.abs(model.predictEndTemp(s.features()) - s.actualEndTempC());
        }
        double mae = absErrSum / n;
        return new FittedModel(w, n, mae);
    }

    private static double @Nullable [] solveWithFixedWeight(
            double[][] a, double[] b, int fixedIdx, double fixedVal
    ) {
        int subSize = FEATURE_COUNT - 1;
        double[][] subA = new double[subSize][subSize];
        double[] subB = new double[subSize];
        int sr = 0;
        for (int r = 0; r < FEATURE_COUNT; r++) {
            if (r == fixedIdx) {
                continue;
            }
            subB[sr] = b[r] - a[r][fixedIdx] * fixedVal;
            int sc = 0;
            for (int c = 0; c < FEATURE_COUNT; c++) {
                if (c == fixedIdx) {
                    continue;
                }
                subA[sr][sc++] = a[r][c];
            }
            sr++;
        }
        double[] subW = solveLinearSystem(subA, subB);
        if (subW == null) {
            return null;
        }
        double[] w = new double[FEATURE_COUNT];
        int si = 0;
        for (int i = 0; i < FEATURE_COUNT; i++) {
            w[i] = (i == fixedIdx) ? fixedVal : subW[si++];
        }
        return w;
    }

    private static double @Nullable [] solveLinearSystem(double[][] matrix, double[] rhs) {
        int n = rhs.length;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            System.arraycopy(matrix[i], 0, m[i], 0, n);
            m[i][n] = rhs[i];
        }

        for (int col = 0; col < n; col++) {
            int pivot = col;
            double maxAbs = Math.abs(m[col][col]);
            for (int row = col + 1; row < n; row++) {
                double candidate = Math.abs(m[row][col]);
                if (candidate > maxAbs) {
                    maxAbs = candidate;
                    pivot = row;
                }
            }
            if (maxAbs < 1e-12) {
                return null;
            }
            if (pivot != col) {
                double[] tmp = m[col];
                m[col] = m[pivot];
                m[pivot] = tmp;
            }
            double diag = m[col][col];
            for (int j = col; j <= n; j++) {
                m[col][j] /= diag;
            }
            for (int row = 0; row < n; row++) {
                if (row == col) {
                    continue;
                }
                double factor = m[row][col];
                if (factor == 0.0) {
                    continue;
                }
                for (int j = col; j <= n; j++) {
                    m[row][j] -= factor * m[col][j];
                }
            }
        }

        double[] sol = new double[n];
        for (int i = 0; i < n; i++) {
            if (!Double.isFinite(m[i][n])) {
                return null;
            }
            sol[i] = m[i][n];
        }
        return sol;
    }
}
