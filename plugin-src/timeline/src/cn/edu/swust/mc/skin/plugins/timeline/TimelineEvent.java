package cn.edu.swust.mc.skin.plugins.timeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 大事记事件。eventDate 是排序键，dateLabel 是可选展示文案。 */
public record TimelineEvent(
        String id,
        String title,
        String summary,
        String eventDate,
        String dateLabel,
        String eventType,
        String termLabel,
        List<String> outgoingMembers,
        List<String> incomingMembers,
        String coverImage,
        List<String> images,
        String detail,
        boolean published,
        boolean clubActive,
        int sort,
        long createdAt,
        long updatedAt) {

    public Map<String, Object> summaryView() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("title", title);
        item.put("summary", summary);
        item.put("eventDate", eventDate);
        item.put("dateLabel", dateLabel);
        item.put("eventType", eventType);
        item.put("termLabel", termLabel);
        item.put("coverImage", coverImage);
        item.put("imageCount", images == null ? 0 : images.size());
        item.put("published", published);
        item.put("clubActive", clubActive);
        item.put("sort", sort);
        item.put("createdAt", createdAt);
        item.put("updatedAt", updatedAt);
        return item;
    }

    public Map<String, Object> detailView() {
        Map<String, Object> item = summaryView();
        item.put("outgoingMembers", outgoingMembers == null ? List.of() : outgoingMembers);
        item.put("incomingMembers", incomingMembers == null ? List.of() : incomingMembers);
        item.put("images", images == null ? List.of() : images);
        item.put("detail", detail);
        return item;
    }

    public static TimelineEvent fromRow(Map<String, Object> row) {
        return new TimelineEvent(
                str(row.get("id")),
                str(row.get("title")),
                str(row.get("summary")),
                str(row.get("event_date")),
                str(row.get("date_label")),
                str(row.get("event_type")),
                str(row.get("term_label")),
                strings(row.get("outgoing_members")),
                strings(row.get("incoming_members")),
                str(row.get("cover_image")),
                strings(row.get("images")),
                str(row.get("detail")),
                num(row.get("published")) != 0,
                num(row.get("club_active")) != 0,
                (int) num(row.get("sort")),
                num(row.get("created_at")),
                num(row.get("updated_at")));
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long num(Object value) {
        if (value instanceof Number number) return number.longValue();
        try { return Long.parseLong(str(value)); } catch (Exception e) { return 0; }
    }

    private static List<String> strings(Object value) {
        if (value == null) return List.of();
        try {
            Object parsed = cn.edu.swust.mc.skin.Json.MAPPER.readValue(str(value), Object.class);
            if (parsed instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object item : list) if (item != null) out.add(String.valueOf(item));
                return out;
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }
}
