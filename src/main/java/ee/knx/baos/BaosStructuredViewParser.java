package ee.knx.baos;

import ee.knx.json.Json;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Extracts apartment title and dedicated room display names from BAOS 777
 * /rest/structured/views/rooms and /rest/structured/functions responses.
 */
public final class BaosStructuredViewParser {

    private BaosStructuredViewParser() {}

    public static BaosRestClient.StructuredView extract(
            @Nullable Map<String, @Nullable Object> roomsResp,
            @Nullable Map<String, @Nullable Object> functionsResp
    ) {
        List<BaosRestClient.RoomGroup> groups = new ArrayList<>();
        Map<Integer, String> namesById = new LinkedHashMap<>();
        List<@Nullable Object> rawGroups = roomsResp != null ? Json.asList(roomsResp.get("groups")) : null;
        if (rawGroups != null) {
            for (Object item : rawGroups) {
                Map<String, @Nullable Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = BaosTimerCodec.safeInt(m.get("id"));
                String name = Json.asString(m.get("name"));
                if (name != null) name = name.trim();
                Integer parent = m.containsKey("parent") ? BaosTimerCodec.safeInt(m.get("parent"))
                        : (m.containsKey("parent_id") ? BaosTimerCodec.safeInt(m.get("parent_id")) : null);
                if (id != null && name != null && !name.isEmpty()) {
                    groups.add(new BaosRestClient.RoomGroup(id, name, parent));
                    namesById.put(id, name);
                }
            }
        }

        Map<String, Integer> roomGroupIds = new LinkedHashMap<>();
        Set<Integer> apartmentGroupIds = new LinkedHashSet<>();

        List<@Nullable Object> rawFunctions = functionsResp != null ? Json.asList(functionsResp.get("functions")) : null;
        if (rawFunctions != null) {
            for (Object item : rawFunctions) {
                Map<String, @Nullable Object> fn = Json.asObject(item);
                if (fn == null) continue;
                Integer roomGroupId = BaosTimerCodec.safeInt(fn.get("room"));
                if (roomGroupId == null || !namesById.containsKey(roomGroupId)) continue;
                List<@Nullable Object> dps = Json.asList(fn.get("function_datapoints"));
                if (dps == null) continue;
                for (Object dpObj : dps) {
                    Integer dp = BaosTimerCodec.safeInt(dpObj);
                    if (dp == null) continue;
                    GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dp);
                    if (spec == null) continue;
                    if (spec.room() == RoomId.APARTMENT) {
                        apartmentGroupIds.add(roomGroupId);
                    } else {
                        roomGroupIds.putIfAbsent(spec.room().id(), roomGroupId);
                    }
                }
            }
        }

        // Only use a BAOS group name as a specific room's display name if that group is dedicated
        // to that single room (not a shared apartment-wide group like "Korter").
        Map<Integer, Integer> groupUsage = new LinkedHashMap<>();
        for (Integer gid : roomGroupIds.values()) {
            groupUsage.merge(gid, 1, Integer::sum);
        }
        Map<String, String> roomDisplayNames = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : roomGroupIds.entrySet()) {
            Integer gid = entry.getValue();
            if (apartmentGroupIds.contains(gid) || groupUsage.getOrDefault(gid, 0) > 1) {
                continue;
            }
            String name = namesById.get(gid);
            if (name != null && !name.isBlank()) {
                roomDisplayNames.put(entry.getKey(), name);
            }
        }

        String apartmentName = resolveApartmentName(roomsResp, groups, namesById, apartmentGroupIds);
        return new BaosRestClient.StructuredView(apartmentName, List.copyOf(groups), Map.copyOf(roomDisplayNames));
    }

    private static @Nullable String resolveApartmentName(
            @Nullable Map<String, @Nullable Object> roomsResp,
            List<BaosRestClient.RoomGroup> groups,
            Map<Integer, String> namesById,
            Set<Integer> apartmentGroupIds
    ) {
        for (Integer apartmentGroupId : apartmentGroupIds) {
            String candidate = namesById.get(apartmentGroupId);
            if (candidate != null && !isKnownSpecificRoom(candidate)) {
                return candidate;
            }
        }

        for (BaosRestClient.RoomGroup g : groups) {
            if (g.parentId() != null && namesById.containsKey(g.parentId())) {
                String parentName = namesById.get(g.parentId());
                if (parentName != null && !isKnownSpecificRoom(parentName)) {
                    return parentName;
                }
            }
        }

        for (BaosRestClient.RoomGroup g : groups) {
            if (!isKnownSpecificRoom(g.name())) {
                return g.name();
            }
        }

        if (roomsResp != null) {
            String topName = Json.asString(roomsResp.get("name"));
            if (topName != null) {
                topName = topName.trim();
                if (!topName.isEmpty() && !"rooms".equalsIgnoreCase(topName)) {
                    return topName;
                }
            }
        }

        return null;
    }

    private static boolean isKnownSpecificRoom(String name) {
        String lower = name.trim().toLowerCase(Locale.ROOT);
        for (RoomId room : RoomId.values()) {
            if (room == RoomId.APARTMENT) continue;
            if (room.id().equals(lower)
                    || room.displayName().toLowerCase(Locale.ROOT).equals(lower)
                    || room.englishName().toLowerCase(Locale.ROOT).equals(lower)) {
                return true;
            }
        }
        return false;
    }
}
