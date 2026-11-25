package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressSpec;

/**
 * Normalization, cEMI decoding, and display formatting for KNX datapoint values.
 */
public final class KnxValueCodec {

    private KnxValueCodec() {}

    public static Object decodeForSpec(GroupAddressSpec spec, CemiFrame frame) {
        if (spec.dpt() == DptType.DPT_1) {
            if (frame.payload().length == 0) {
                return DptCodec.decodeDpt1(frame.apciSmall());
            }
            return (frame.payload()[0] & 0x01) != 0;
        }
        if (spec.dpt() == DptType.DPT_9_001 && frame.payload().length >= 2) {
            return DptCodec.decodeDpt9(frame.payload());
        }
        return null;
    }

    public static String formatUnknownPayload(CemiFrame frame) {
        byte[] p = frame.payload();
        if (p.length == 0) {
            return String.valueOf(frame.apciSmall());
        }
        if (p.length == 2) {
            return String.format("%.2f (2B)", DptCodec.decodeDpt9(p));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02x", p[i] & 0xFF));
        }
        return sb.toString();
    }

    public static Object normalizeValue(DptType dpt, Object raw) {
        if (raw == null) return null;
        return switch (dpt) {
            case DPT_1 -> Json.asBoolean(raw);
            case DPT_9_001 -> {
                Double d = Json.asDouble(raw);
                yield d == null ? null : Math.round(d * 100.0) / 100.0;
            }
        };
    }

    public static String formatValue(DptType dpt, Object value) {
        if (value == null) return "—";
        return switch (dpt) {
            case DPT_1 -> Boolean.TRUE.equals(value) ? "1 (ON / Home)" : "0 (OFF / Away)";
            case DPT_9_001 -> String.format("%.1f °C", ((Number) value).doubleValue());
        };
    }
}
