package ee.knx.knx;

import ee.knx.json.Json;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressSpec;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

/**
 * Normalization, cEMI decoding, and display formatting for KNX datapoint values.
 */
public final class KnxValueCodec {

    private KnxValueCodec() {}

    public static @Nullable Object decodeForSpec(GroupAddressSpec spec, CemiFrame frame) {
        if (spec.dpt() == DptType.DPT_1) {
            if (frame.payload().length == 0) {
                return DptCodec.decodeDpt1(frame.apciSmall());
            }
            return (frame.payload()[0] & 0x01) != 0;
        }
        if (spec.dpt() == DptType.DPT_9_001 && frame.payload().length >= 2) {
            double v = DptCodec.decodeDpt9(frame.payload());
            return Double.isFinite(v) ? v : null;
        }
        return null;
    }

    public static String formatUnknownPayload(CemiFrame frame) {
        byte[] p = frame.payload();
        if (p.length == 0) {
            return String.valueOf(frame.apciSmall());
        }
        if (p.length == 2) {
            double v = DptCodec.decodeDpt9(p);
            return Double.isFinite(v) ? String.format(Locale.ROOT, "%.2f (2B)", v) : "invalid (2B)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.ROOT, "%02x", p[i] & 0xFF));
        }
        return sb.toString();
    }

    public static @Nullable Object normalizeValue(DptType dpt, @Nullable Object raw) {
        if (raw == null) return null;
        try {
            return switch (dpt) {
                case DPT_1 -> Json.asBoolean(raw);
                case DPT_9_001 -> {
                    Double d = Json.asDouble(raw);
                    if (d == null || !Double.isFinite(d)) {
                        yield null;
                    }
                    yield Math.round(d * 100.0) / 100.0;
                }
            };
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static String formatValue(DptType dpt, @Nullable Object value) {
        if (value == null) return "—";
        return switch (dpt) {
            case DPT_1 -> Boolean.TRUE.equals(value) ? "1 (ON / Home)" : "0 (OFF / Away)";
            case DPT_9_001 -> (value instanceof Number n && Double.isFinite(n.doubleValue()))
                    ? String.format(Locale.ROOT, "%.1f °C", n.doubleValue())
                    : "—";
        };
    }
}
