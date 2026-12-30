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

    public sealed interface FireplaceApiOutcome
            permits FireplaceApiOutcome.Accepted, FireplaceApiOutcome.Ignored {
        FireplaceStatus status();

        default boolean isAccepted() {
            return this instanceof Accepted;
        }

        record Accepted(FireplaceStatus status) implements FireplaceApiOutcome {}

        record Ignored(FireplaceStatus status, String reason) implements FireplaceApiOutcome {}
    }

    public sealed interface AutoCo2Outcome
            permits AutoCo2Outcome.NoChange, AutoCo2Outcome.Changed {
        AutoCo2Outcome NO_CHANGE = NoChange.INSTANCE;

        enum NoChange implements AutoCo2Outcome {
            INSTANCE
        }

        record Changed(boolean boostStarted, String logMessage) implements AutoCo2Outcome {
            public Changed(String logMessage) {
                this(false, logMessage);
            }
        }
    }

    public record VentilationProfileResult(boolean valloxUpdated, boolean hookTriggered) {}

    public enum HeatingLogState {
        UNAVAILABLE,
        OFF,
        ON,
        SUPPRESSED;

        public @Nullable Boolean toLogBoolean() {
            return switch (this) {
                case OFF -> Boolean.FALSE;
                case ON -> Boolean.TRUE;
                case SUPPRESSED, UNAVAILABLE -> null;
            };
        }
    }

    public record ValloxLogTelemetry(boolean cellBypass, HeatingLogState heating, int fanPct) {}
}
