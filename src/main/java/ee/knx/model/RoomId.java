package ee.knx.model;

import org.jspecify.annotations.Nullable;

public enum RoomId {
    APARTMENT("apartment", "Korter", "Apartment", "1.1.2"),
    VANNITUBA("vannituba", "Vannituba", "Bathroom", "1.1.11"),
    ELUTUBA("elutuba", "Elutuba", "Living Room", "1.1.12"),
    MAGAMISTUBA("magamistuba", "Magamistuba", "Bedroom", "1.1.13");

    private final String id;
    private final String name;
    private final String englishName;
    private final String controllerPa;

    RoomId(String id, String name, String englishName, String controllerPa) {
        this.id = id;
        this.name = name;
        this.englishName = englishName;
        this.controllerPa = controllerPa;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return name;
    }

    public String englishName() {
        return englishName;
    }

    public String controllerPa() {
        return controllerPa;
    }

    public static @Nullable RoomId fromId(@Nullable String id) {
        if (id == null) return null;
        for (RoomId r : values()) {
            if (r.id.equalsIgnoreCase(id.trim())) {
                return r;
            }
        }
        return null;
    }
}
