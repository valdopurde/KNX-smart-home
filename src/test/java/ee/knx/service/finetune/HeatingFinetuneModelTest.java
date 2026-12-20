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
    void learnsSyntheticThermalPhysicsAccuratelyAcrossHeatingSeason() {
        // Synthetic ground truth:
        // T_23 = 19.8 + 0.70*(T_start - 20.5) + 0.32*elutubaArea + 0.03*otherArea
        //        + 0.06*outTemp - 0.12*(outRh/100) + 0.05*(inRh/100) + 0.35*solar
        List<HeatingFinetuneModel.Sample> samples = new ArrayList<>();
        for (int day = 0; day < 45; day++) {
            double tStart = 19.8 + 0.8 * Math.sin(day * 0.4);
            double elArea = 1.5 + 3.0 * ((day % 7) / 6.0);
            double otherArea = 8.0 + 4.0 * Math.cos(day * 0.25);
            double outTemp = -10.0 + 18.0 * ((day % 11) / 10.0);
            double outRh = 55.0 + 35.0 * Math.abs(Math.sin(day * 0.6));
            double inRh = 30.0 + 15.0 * Math.abs(Math.cos(day * 0.3));
            double solar = 0.2 + 3.5 * ((day % 5) / 4.0);

            double actualEnd = 19.8
                    + 0.70 * (tStart - HeatingFinetuneModel.TEMP_START_CENTER)
                    + 0.32 * elArea
                    + 0.03 * otherArea
                    + 0.06 * outTemp
                    - 0.12 * (outRh / 100.0)
                    + 0.05 * (inRh / 100.0)
                    + 0.35 * solar;
            samples.add(new HeatingFinetuneModel.Sample(
                    new HeatingFinetuneModel.Features(tStart, elArea, otherArea, outTemp, outRh, inRh, solar),
                    actualEnd));
        }

        HeatingFinetuneModel.FittedModel fitted = HeatingFinetuneModel.fit(samples);
        assertEquals(45, fitted.trainedDays());
        assertNotNull(fitted.maeC());
        assertTrue(fitted.maeC() < 0.08, "Expected tight MAE on clean synthetic data, got " + fitted.maeC());

        // Solve for required area on a test day and verify predicted 23:00 temp hits target 20.8°C
        HeatingFinetuneModel.Features query = new HeatingFinetuneModel.Features(
                20.1, 0.0, 10.0, -3.0, 80.0, 38.0, 1.5);
        double reqArea = fitted.solveRequiredElutubaArea(20.8, query);
        double predicted = fitted.predictEndTemp(new HeatingFinetuneModel.Features(
                20.1, reqArea, 10.0, -3.0, 80.0, 38.0, 1.5));
        assertEquals(20.8, predicted, 0.02);
    }
}
