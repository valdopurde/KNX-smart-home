package ee.knx.model;

public enum DptType {
    DPT_1("1.xxx", "1-bit"),
    DPT_9_001("9.001", "°C");

    private final String code;
    private final String unit;

    DptType(String code, String unit) {
        this.code = code;
        this.unit = unit;
    }

    public String code() {
        return code;
    }

    public String unit() {
        return unit;
    }
}
