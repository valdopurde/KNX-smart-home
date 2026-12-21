package ee.knx.service.finetune;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HeatingFinetuneModelTest {

    @Test
    void coldStartUsesPhysicalPriorsAndRespondsSensiblyToWeatherAndSolar() {
        HeatingFinetuneModel.FittedModel prior = HeatingFinetuneModel.fit(List.of());
        assertEquals(0, prior.trainedDays());
        assertNull(prior.maeC());

        double coldCloudyReq = prior.solveRequiredElutubaArea(20.8,
                new HeatingFinetuneModel.Features(20.2, 0.0, 10.0, -8.0, 85.0, 35.0, 0.2));
        double mildSunnyReq = prior.solveRequiredElutubaArea(20.8,
                new HeatingFinetuneModel.Features(20.2, 0.0, 10.0, 4.0, 70.0, 35.0, 3.2));

        assertTrue(coldCloudyReq > mildSunnyReq,
                "Cold cloudy day should require more heating area than mild sunny day: "
                        + coldCloudyReq + " vs " + mildSunnyReq);
    }

    @Test
    void coldStartHeatLossScalesWithInsideMinusOutsideTempEvenWhenStartEqualsTarget() {
        HeatingFinetuneModel.FittedModel prior = HeatingFinetuneModel.fit(List.of());
        // Day 1 scenario: 05:30 temp already equals 20.8°C target, Vannituba runs all day (otherArea=32),
        // overcast Tallinn day (0.0 solar to isolate envelope heat loss).
        HeatingFinetuneModel.Features mildAboveZero =
                new HeatingFinetuneModel.Features(20.8, 0.0, 32.0, 2.0, 80.0, 40.0, 0.0);
        HeatingFinetuneModel.Features freezingCold =
                new HeatingFinetuneModel.Features(20.8, 0.0, 32.0, -12.0, 80.0, 40.0, 0.0);

        double mildLoss = 20.8 - prior.predictEndTemp(mildAboveZero);
        double coldLoss = 20.8 - prior.predictEndTemp(freezingCold);

        // Above 0°C outside: mild natural loss (~0.2–0.3°C)
        assertTrue(mildLoss >= 0.15 && mildLoss <= 0.40,
                "Expected ~0.2–0.3°C natural loss at +2°C outside, got " + mildLoss);
        // Sub-zero outside: substantially larger loss due to larger (inside - outside) delta
        assertTrue(coldLoss > mildLoss + 0.30,
                "Expected larger loss at -12°C than +2°C: cold=" + coldLoss + " vs mild=" + mildLoss);

        double mildReqArea = prior.solveRequiredElutubaArea(20.8, mildAboveZero);
        double coldReqArea = prior.solveRequiredElutubaArea(20.8, freezingCold);
        assertTrue(mildReqArea > 0.5, "Must still request positive heating area at +2°C: " + mildReqArea);
        assertTrue(coldReqArea > mildReqArea * 2.0,
                "Cold frost day should need much more heating area than mild day: "
                        + coldReqArea + " vs " + mildReqArea);
    }

    @Test
    void learnsSyntheticThermalPhysicsAccuratelyAcrossHeatingSeason() {
        // Synthetic Newtonian ground truth:
        // ΔT = 0.40 - 0.038*(T_start - outTemp) + 0.30*elutubaArea + 0.02*(otherArea - 20)
        //      - 0.10*((outRh - 80)/100) + 0.05*((inRh - 40)/100) + 0.35*solar
        List<HeatingFinetuneModel.Sample> samples = new ArrayList<>();
        for (int day = 0; day < 45; day++) {
            double tStart = 19.8 + 0.8 * Math.sin(day * 0.4);
            double elArea = 1.5 + 3.0 * ((day % 7) / 6.0);
            double otherArea = 16.0 + 10.0 * Math.cos(day * 0.25);
            double outTemp = -12.0 + 20.0 * ((day % 11) / 10.0);
            double outRh = 55.0 + 35.0 * Math.abs(Math.sin(day * 0.6));
            double inRh = 30.0 + 15.0 * Math.abs(Math.cos(day * 0.3));
            double solar = 0.2 + 3.5 * ((day % 5) / 4.0);

            double deltaT = 0.40
                    - 0.038 * (tStart - outTemp)
                    + 0.30 * elArea
                    + 0.02 * (otherArea - HeatingFinetuneModel.OTHER_AREA_CENTER)
                    - 0.10 * ((outRh - HeatingFinetuneModel.OUTDOOR_RH_CENTER) / 100.0)
                    + 0.05 * ((inRh - HeatingFinetuneModel.INDOOR_RH_CENTER) / 100.0)
                    + 0.35 * solar;
            samples.add(new HeatingFinetuneModel.Sample(
                    new HeatingFinetuneModel.Features(tStart, elArea, otherArea, outTemp, outRh, inRh, solar),
                    tStart + deltaT));
        }

        HeatingFinetuneModel.FittedModel fitted = HeatingFinetuneModel.fit(samples);
        assertEquals(45, fitted.trainedDays());
        assertNotNull(fitted.maeC());
        assertTrue(fitted.maeC() < 0.08, "Expected tight MAE on clean synthetic data, got " + fitted.maeC());

        // Solve for required area on a test day and verify predicted 23:00 temp hits target 20.8°C
        HeatingFinetuneModel.Features query = new HeatingFinetuneModel.Features(
                20.1, 0.0, 22.0, -3.0, 80.0, 38.0, 1.5);
        double reqArea = fitted.solveRequiredElutubaArea(20.8, query);
        double predicted = fitted.predictEndTemp(new HeatingFinetuneModel.Features(
                20.1, reqArea, 22.0, -3.0, 80.0, 38.0, 1.5));
        assertEquals(20.8, predicted, 0.02);
    }
}
