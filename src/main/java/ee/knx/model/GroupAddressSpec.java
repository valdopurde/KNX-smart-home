package ee.knx.model;

import ee.knx.knx.GroupAddress;
import org.jspecify.annotations.Nullable;

import java.util.List;

public record GroupAddressSpec(
        String ga,
        GroupAddress parsedGa,
        String key,
        RoomId room,
        DptType dpt,
        List<Integer> baosDps,
        @Nullable Integer defaultWriteDp,
        boolean writable,
        String label,
        String notes
) {
    public GroupAddressSpec(
            String ga,
            String key,
            RoomId room,
            DptType dpt,
            List<Integer> baosDps,
            @Nullable Integer defaultWriteDp,
            boolean writable,
            String label,
            String notes
    ) {
        this(ga, GroupAddress.parse(ga), key, room, dpt, baosDps, defaultWriteDp, writable, label, notes);
    }

    public boolean isBaosExposed() {
        return baosDps != null && !baosDps.isEmpty();
    }
}
