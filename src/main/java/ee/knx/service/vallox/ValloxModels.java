package ee.knx.service.vallox;

import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Public status DTOs and operation outcome records for {@link ValloxService}.
 */
public final class ValloxModels {

    private ValloxModels() {}

    @JsonObject
    public record CoolingStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            List<String> disabledReasons,
            boolean canExtend,
            int extendMinutes
    ) {}

    @JsonObject
    public record BoostStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            @Nullable String disabledReason,
            boolean canExtend,
            int extendMinutes
    ) {}

    @JsonObject
    public record FireplaceStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            int configuredMinutes,
            String buttonLabel,
            @Nullable String disabledReason,
            @Nullable Double lastPlugWatts,
            @Nullable String lastPlugPollAt,
            @Nullable String lastPlugError
    ) {
        @JsonProperty("fireplaceActive")
        public boolean isActive() {
            return ValloxService.STATE_RUNNING.equals(state);
        }
    }

    public record FireplaceApiOutcome(FireplaceStatus status, boolean accepted, @Nullable String reason) {
        public FireplaceApiOutcome(FireplaceStatus status, boolean accepted) {
            this(status, accepted, null);
        }
    }

    public record AutoCo2Outcome(boolean changed, boolean boostStarted, @Nullable String logMessage) {
        public static final AutoCo2Outcome NO_CHANGE = new AutoCo2Outcome(false, false, null);

        public AutoCo2Outcome(boolean changed, @Nullable String logMessage) {
            this(changed, false, logMessage);
        }
    }

    public record VentilationProfileResult(boolean valloxUpdated, boolean hookTriggered) {}

    public record ValloxLogTelemetry(boolean cellBypass, @Nullable Boolean heating, int fanPct) {}
}
