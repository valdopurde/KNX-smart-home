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

    public sealed interface ModeSettingsUpdate permits
            ModeSettingsUpdate.Home,
            ModeSettingsUpdate.Away,
            ModeSettingsUpdate.Boost,
            ModeSettingsUpdate.Cooling,
            ModeSettingsUpdate.Fireplace {

        String modeName();

        record Home(@Nullable Integer fanSpeedPct, @Nullable Double targetTempC) implements ModeSettingsUpdate {
            @Override
            public String modeName() {
                return "home";
            }
        }

        record Away(@Nullable Integer fanSpeedPct, @Nullable Double targetTempC) implements ModeSettingsUpdate {
            @Override
            public String modeName() {
                return "away";
            }
        }

        record Boost(@Nullable Integer fanSpeedPct, @Nullable Double targetTempC) implements ModeSettingsUpdate {
            @Override
            public String modeName() {
                return "boost";
            }
        }

        record Cooling(
                @Nullable Integer extractFanPct,
                @Nullable Integer supplyFanPct,
                @Nullable Double targetTempC
        ) implements ModeSettingsUpdate {
            public static Cooling uniformFan(int fanSpeedPct, @Nullable Double targetTempC) {
                return new Cooling(fanSpeedPct, fanSpeedPct, targetTempC);
            }

            @Override
            public String modeName() {
                return "cooling";
            }
        }

        record Fireplace(
                @Nullable Integer extractFanPct,
                @Nullable Integer supplyFanPct
        ) implements ModeSettingsUpdate {
            @Override
            public String modeName() {
                return "fireplace";
            }
        }
    }

    public record ValloxLogTelemetry(boolean cellBypass, HeatingLogState heating, int fanPct) {}
}
