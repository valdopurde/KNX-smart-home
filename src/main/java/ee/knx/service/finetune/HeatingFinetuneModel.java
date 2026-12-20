package ee.knx.service.finetune;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Pure-Java physics-informed Bayesian Ridge Regression predicting Elutuba's 23:00 temperature from
 * 05:30 starting conditions, scheduled heating demand areas, outdoor/indoor humidity, calibrated
 * outdoor temperature, and vertical south-facing solar radiation.
 *
 * <p>Regularizes weights toward physical priors so early days (1–20) stay stable while smoothly
 * converging to the apartment's learned thermal dynamics as history accumulates.
 */
final class HeatingFinetuneModel {

    static final int FEATURE_COUNT = 8;
    static final double TEMP_START_CENTER = 20.5;
    static final double DECAY_PER_DAY = 0.985;
    static final double MIN_ELUTUBA_AREA_SLOPE = 0.05; // Prevent noisy data from inverting heating direction

    // Physical priors for:
    // [0] intercept (°C at centered baseline)
    // [1] (tStartElutuba - 20.5) (°C/°C)
    // [2] elutubaArea (°C per °C·h)
    // [3] otherArea (°C per °C·h)
    // [4] outdoorTempC (°C/°C)
    // [5] outdoorRhPct / 100
    // [6] indoorRh530Pct / 100
    // [7] solarSouthKwh (°C per kWh/m²)
    private static final double[] PRIOR_MEAN = {
            20.10, 0.65, 0.25, 0.04, 0.05, -0.10, 0.00, 0.25
    };
    private static final double[] PRIOR_LAMBDA = {
            0.15, 2.0, 3.0, 4.0, 3.0, 5.0, 5.0, 3.0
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
        double[] toVector() {
            return new double[] {
                    1.0,
                    tStartElutuba - TEMP_START_CENTER,
                    elutubaArea,
                    otherArea,
                    outdoorTempC,
                    outdoorRhPct / 100.0,
                    indoorRh530Pct / 100.0,
                    solarSouthKwh
            };
        }
    }

    record Sample(Features features, double actualEndTempC) {}

    record FittedModel(double[] weights, int trainedDays, @Nullable Double maeC) {

        static FittedModel priorOnly() {
            return new FittedModel(PRIOR_MEAN.clone(), 0, null);
        }

        double predictEndTemp(Features f) {
            double[] x = f.toVector();
            double sum = 0.0;
            for (int i = 0; i < FEATURE_COUNT; i++) {
                sum += weights[i] * x[i];
            }
            return sum;
        }

        /**
         * Algebraically solves for the required Elutuba scheduled heating area (°C·h) to reach
         * {@code targetTempC} at 23:00 given the other known 05:30 &amp; forecast features.
         */
        double solveRequiredElutubaArea(double targetTempC, Features fWithoutArea) {
            double[] x = fWithoutArea.toVector();
            double baselineWithoutElutuba = 0.0;
            for (int i = 0; i < FEATURE_COUNT; i++) {
                if (i == 2) {
                    continue;
                }
                baselineWithoutElutuba += weights[i] * x[i];
            }
            double slope = Math.max(MIN_ELUTUBA_AREA_SLOPE, weights[2]);
            double required = (targetTempC - baselineWithoutElutuba) / slope;
            return Math.max(0.0, required);
        }
    }

    private HeatingFinetuneModel() {}

    /**
     * Fits weighted Bayesian Ridge Regression across {@code samples} ordered chronologically
     * (oldest first, newest last).
     */
    static FittedModel fit(List<Sample> samples) {
        if (samples == null || samples.isEmpty()) {
            return FittedModel.priorOnly();
        }
        double[][] a = new double[FEATURE_COUNT][FEATURE_COUNT];
        double[] b = new double[FEATURE_COUNT];

        // Seed normal equations with Bayesian prior: Lambda * w_prior
        for (int i = 0; i < FEATURE_COUNT; i++) {
            a[i][i] = PRIOR_LAMBDA[i];
            b[i] = PRIOR_LAMBDA[i] * PRIOR_MEAN[i];
        }

        int n = samples.size();
        for (int idx = 0; idx < n; idx++) {
            Sample s = samples.get(idx);
            double ageDays = (n - 1) - idx;
            double recencyWeight = Math.pow(DECAY_PER_DAY, ageDays);
            double[] x = s.features().toVector();
            double y = s.actualEndTempC();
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
            w[2] = MIN_ELUTUBA_AREA_SLOPE;
        }

        FittedModel model = new FittedModel(w, n, null);
        double absErrSum = 0.0;
        for (Sample s : samples) {
            absErrSum += Math.abs(model.predictEndTemp(s.features()) - s.actualEndTempC());
        }
        double mae = absErrSum / n;
        return new FittedModel(w, n, mae);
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
