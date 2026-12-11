package cn.edu.swust.mc.skin.plugins.timeline;

import cn.edu.swust.mc.skin.Authz;
import cn.edu.swust.mc.skin.Web;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 事件校验与 CRUD。 */
final class TimelineService {
    private static final int MAX_IMAGES = 12;
    private static final int MAX_DETAIL = 50_000;
    private static final int MAX_ROSTER = 30;
    private static final int MAX_MEMBER = 40;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final List<String> TYPES = List.of("ARTICLE", "TEXT", "ELECTION", "MILESTONE", "AWARD");

    private final TimelineStore store;

    TimelineService(TimelineStore store) {
        this.store = store;
    }

    List<TimelineEvent> all() {
        try {
            return store.listAll();
        } catch (Exception e) {
            throw new IllegalStateException("读取大事记失败：" + e.getMessage(), e);
        }
    }

    List<TimelineEvent> published() {
        return all().stream().filter(TimelineEvent::published).toList();
    }

    TimelineEvent require(String id) {
        try {
            TimelineEvent event = store.find(id);
            if (event == null) throw Web.notFound("事件不存在或已删除");
            return event;
        } catch (Web.HttpError e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("读取事件失败：" + e.getMessage(), e);
        }
    }

    TimelineEvent requirePublished(String id) {
        TimelineEvent event = require(id);
        if (!event.published()) throw Web.notFound("事件不存在或尚未发布");
        return event;
    }

    TimelineEvent create(Map<String, Object> payload) {
        Normalized n = normalize(payload, true);
        long now = System.currentTimeMillis();
        TimelineEvent event = new TimelineEvent(TimelineStore.newId(), n.title, n.summary, n.eventDate,
                n.dateLabel, n.eventType, n.termLabel, n.outgoing, n.incoming, n.coverImage, n.images,
                n.detail, n.published, n.clubActive, n.sort, now, now);
        save(event);
        return event;
    }

    TimelineEvent update(String id, Map<String, Object> payload) {
        TimelineEvent old = require(id);
        Normalized n = normalize(payload, old.clubActive());
        TimelineEvent event = new TimelineEvent(old.id(), n.title, n.summary, n.eventDate, n.dateLabel,
                n.eventType, n.termLabel, n.outgoing, n.incoming, n.coverImage, n.images, n.detail,
                n.published, n.clubActive, n.sort, old.createdAt(), System.currentTimeMillis());
        save(event);
        return event;
    }

    TimelineEvent setPublished(String id, boolean published) {
        TimelineEvent old = require(id);
        TimelineEvent event = new TimelineEvent(old.id(), old.title(), old.summary(), old.eventDate(),
                old.dateLabel(), old.eventType(), old.termLabel(), old.outgoingMembers(), old.incomingMembers(),
                old.coverImage(), old.images(), old.detail(), published, old.clubActive(), old.sort(),
                old.createdAt(), System.currentTimeMillis());
        save(event);
        return event;
    }

    void delete(String id) {
        require(id);
        try {
            store.delete(id);
        } catch (Exception e) {
            throw new IllegalStateException("删除事件失败：" + e.getMessage(), e);
        }
    }

    private void save(TimelineEvent event) {
        try {
            store.save(event);
        } catch (Exception e) {
            throw new IllegalStateException("保存事件失败：" + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Normalized normalize(Map<String, Object> body, boolean fallbackClubActive) {
        if (body == null) throw Web.badRequest("请求体不能为空");
        String title = text(body.get("title"));
        if (title.isEmpty()) throw Web.badRequest("标题不能为空");
        if (title.length() > 60) throw Web.badRequest("标题不能超过 60 字");
        String summary = text(body.get("summary"));
        if (summary.length() > 200) throw Web.badRequest("简述不能超过 200 字");
        String eventDate = text(body.get("eventDate"));
        if (eventDate.isEmpty()) throw Web.badRequest("事件时间不能为空");
        try {
            eventDate = LocalDate.parse(eventDate, DATE).format(DATE);
        } catch (Exception e) {
            throw Web.badRequest("事件时间格式不正确，应为 YYYY-MM-DD");
        }
        String dateLabel = text(body.get("dateLabel"));
        if (dateLabel.length() > 40) throw Web.badRequest("时间展示文案不能超过 40 字");
        String eventType = text(body.get("eventType"));
        if (eventType.isEmpty()) eventType = "ARTICLE";
        eventType = eventType.toUpperCase(Locale.ROOT);
        if (!TYPES.contains(eventType)) throw Web.badRequest("未知事件类型：" + eventType);

        String coverImage = "TEXT".equals(eventType) ? "" : mediaUrl(body.get("coverImage"));
        List<String> images = new ArrayList<>();
        if (!"TEXT".equals(eventType)) {
            for (Object item : list(body.get("images"))) {
                String url = mediaUrl(item);
                if (!url.isEmpty()) images.add(url);
            }
            if (images.size() > MAX_IMAGES) throw Web.badRequest("图集最多 " + MAX_IMAGES + " 张图片");
        }
        String termLabel = "";
        List<String> outgoing = List.of();
        List<String> incoming = List.of();
        if ("ELECTION".equals(eventType)) {
            termLabel = text(body.get("termLabel"));
            if (termLabel.length() > 20) throw Web.badRequest("届次不能超过 20 字");
            outgoing = roster(body.get("outgoingMembers"), "卸任");
            incoming = roster(body.get("incomingMembers"), "新任");
        }
        String detail = text(body.get("detail"));
        if (detail.length() > MAX_DETAIL) throw Web.badRequest("详情内容过长");
        boolean published = Authz.bool(body.get("published"));
        boolean clubActive = body.containsKey("clubActive") ? Authz.bool(body.get("clubActive")) : fallbackClubActive;
        int sort = Math.max(-9999, Math.min(9999, Authz.num(body.get("sort"))));
        return new Normalized(title, summary, eventDate, dateLabel, eventType, termLabel,
                outgoing, incoming, coverImage, List.copyOf(images), detail, published, clubActive, sort);
    }

    private static String mediaUrl(Object value) {
        String url = text(value);
        if (url.isEmpty()) return "";
        if (url.length() > 500) throw Web.badRequest("图片地址过长");
        if (url.matches("^/api/plugins/timeline/media\\?file=[a-f0-9]{32}\\.(png|jpg|gif|webp)$")) {
            return url;
        }
        throw Web.badRequest("图片地址不合法，请通过上传添加图片");
    }

    private static List<String> roster(Object value, String label) {
        List<String> out = new ArrayList<>();
        for (Object item : list(value)) {
            String member = text(item);
            if (member.isEmpty()) continue;
            if (member.length() > MAX_MEMBER) throw Web.badRequest(label + "名单单条不能超过 " + MAX_MEMBER + " 字");
            out.add(member);
        }
        if (out.size() > MAX_ROSTER) throw Web.badRequest(label + "名单最多 " + MAX_ROSTER + " 条");
        return List.copyOf(out);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    @SuppressWarnings("unchecked")
    private static List<?> list(Object value) {
        return value instanceof List<?> items ? items : List.of();
    }

    private record Normalized(String title, String summary, String eventDate, String dateLabel,
                              String eventType, String termLabel, List<String> outgoing,
                              List<String> incoming, String coverImage, List<String> images,
                              String detail, boolean published, boolean clubActive, int sort) {
    }
}
