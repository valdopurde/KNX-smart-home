package ee.knx.baos;

import ee.knx.json.Json;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Extracts apartment title and dedicated room display names from BAOS 777
 * /rest/structured/views/rooms and /rest/structured/functions responses.
 */
public final class BaosStructuredViewParser {

    private BaosStructuredViewParser() {}

    public static BaosRestClient.StructuredView extract(
            Map<String, Object> roomsResp,
            Map<String, Object> functionsResp
    ) {
        List<BaosRestClient.RoomGroup> groups = new ArrayList<>();
        Map<Integer, String> namesById = new LinkedHashMap<>();
        List<Object> rawGroups = roomsResp != null ? Json.asList(roomsResp.get("groups")) : null;
        if (rawGroups != null) {
            for (Object item : rawGroups) {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = safeInt(m.get("id"));
                String name = Json.asString(m.get("name"));
                if (name != null) name = name.trim();
                Integer parent = m.containsKey("parent") ? safeInt(m.get("parent"))
                        : (m.containsKey("parent_id") ? safeInt(m.get("parent_id")) : null);
                if (id != null && name != null && !name.isEmpty()) {
                    groups.add(new BaosRestClient.RoomGroup(id, name, parent));
                    namesById.put(id, name);
                }
            }
        }

        Map<String, Integer> roomGroupIds = new LinkedHashMap<>();
        Integer apartmentGroupId = null;

        List<Object> rawFunctions = functionsResp != null ? Json.asList(functionsResp.get("functions")) : null;
        if (rawFunctions != null) {
            for (Object item : rawFunctions) {
                Map<String, Object> fn = Json.asObject(item);
                if (fn == null) continue;
                Integer roomGroupId = safeInt(fn.get("room"));
                if (roomGroupId == null || !namesById.containsKey(roomGroupId)) continue;
                List<Object> dps = Json.asList(fn.get("function_datapoints"));
                if (dps == null) continue;
                for (Object dpObj : dps) {
                    Integer dp = safeInt(dpObj);
                    if (dp == null) continue;
                    GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dp);
                    if (spec == null) continue;
                    if (spec.room() == RoomId.APARTMENT) {
                        if (apartmentGroupId == null) {
                            apartmentGroupId = roomGroupId;
                        }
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
            if (gid.equals(apartmentGroupId) || groupUsage.getOrDefault(gid, 0) > 1) {
                continue;
            }
            String name = namesById.get(gid);
            if (name != null && !name.isBlank()) {
                roomDisplayNames.put(entry.getKey(), name);
            }
        }

        String apartmentName = resolveApartmentName(roomsResp, groups, namesById, apartmentGroupId);
        return new BaosRestClient.StructuredView(apartmentName, List.copyOf(groups), Map.copyOf(roomDisplayNames));
    }

    private static Integer safeInt(Object v) {
        try {
            return Json.asInt(v);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String resolveApartmentName(
            Map<String, Object> roomsResp,
            List<BaosRestClient.RoomGroup> groups,
            Map<Integer, String> namesById,
            Integer apartmentGroupId
    ) {
        if (apartmentGroupId != null) {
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
