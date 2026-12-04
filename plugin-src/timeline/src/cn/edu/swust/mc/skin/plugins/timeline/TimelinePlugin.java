package cn.edu.swust.mc.skin.plugins.timeline;

import cn.edu.swust.mc.skin.Authz;
import cn.edu.swust.mc.skin.Web;
import cn.edu.swust.mc.skin.plugin.PluginContext;
import cn.edu.swust.mc.skin.plugin.PluginRequest;
import cn.edu.swust.mc.skin.plugin.PluginResponse;
import cn.edu.swust.mc.skin.plugin.SkinPlugin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 皮肤站「大事记」插件。 */
public final class TimelinePlugin implements SkinPlugin {
    private TimelineStore store;
    private TimelineService service;
    private TimelineMedia media;

    @Override
    public void activate(PluginContext context) throws Exception {
        store = new TimelineStore(context);
        service = new TimelineService(store);
        media = new TimelineMedia(store.mediaDir());
        context.registerRoute("GET", "/events", this::publicEvents);
        context.registerRoute("GET", "/media", this::media);
        context.registerAdminRoute("GET", "/admin/events", this::adminEvents);
        context.registerAdminRoute("POST", "/admin/events", this::create);
        context.registerAdminRoute("PUT", "/admin/events", this::update);
        context.registerAdminRoute("DELETE", "/admin/events", this::delete);
        context.registerAdminRoute("POST", "/admin/events/publish", this::publish);
        context.registerAdminRoute("POST", "/admin/upload", this::upload);
        context.info("大事记插件已就绪");
    }

    @Override
    public void deactivate() {
        if (store != null) store.close();
        store = null;
        service = null;
        media = null;
    }

    private Object publicEvents(PluginRequest request) {
        String id = Authz.str(request.query("id")).trim();
        if (!id.isEmpty()) return service.requirePublished(id).detailView();
        List<Map<String, Object>> items = new ArrayList<>();
        for (TimelineEvent event : service.published()) items.add(event.summaryView());
        return Map.of("records", items);
    }

    private Object media(PluginRequest request) throws Exception {
        try {
            return media.serve(Authz.str(request.query("file")).trim());
        } catch (IllegalArgumentException e) {
            throw Web.notFound(e.getMessage());
        }
    }

    private Object adminEvents(PluginRequest request) {
        String id = Authz.str(request.query("id")).trim();
        if (!id.isEmpty()) return service.require(id).detailView();
        String keyword = Authz.str(request.query("keyword")).trim().toLowerCase(Locale.ROOT);
        String status = Authz.str(request.query("status")).trim();
        String type = Authz.str(request.query("type")).trim().toUpperCase(Locale.ROOT);
        int page = Math.max(1, Authz.num(request.query("page")));
        int size = Math.max(1, Math.min(100, Authz.num(request.query("size")) == 0 ? 20 : Authz.num(request.query("size"))));
        List<TimelineEvent> filtered = service.all().stream()
                .filter(event -> keyword.isEmpty()
                        || event.title().toLowerCase(Locale.ROOT).contains(keyword)
                        || event.summary().toLowerCase(Locale.ROOT).contains(keyword)
                        || event.dateLabel().toLowerCase(Locale.ROOT).contains(keyword))
                .filter(event -> "published".equals(status) ? event.published()
                        : !"draft".equals(status) || !event.published())
                .filter(event -> type.isEmpty() || event.eventType().equals(type))
                .toList();
        int from = Math.min((page - 1) * size, filtered.size());
        int to = Math.min(from + size, filtered.size());
        List<Map<String, Object>> items = new ArrayList<>();
        for (TimelineEvent event : filtered.subList(from, to)) items.add(event.summaryView());
        return Map.of("records", items, "total", filtered.size(), "page", page, "size", size);
    }

    private Object create(PluginRequest request) throws Exception {
        return service.create(request.json()).detailView();
    }

    private Object update(PluginRequest request) throws Exception {
        String id = Authz.str(request.query("id")).trim();
        if (id.isEmpty()) id = Authz.str(request.json().get("id")).trim();
        return service.update(id, request.json()).detailView();
    }

    private Object delete(PluginRequest request) {
        service.delete(Authz.str(request.query("id")).trim());
        return Map.of("deleted", true);
    }

    private Object publish(PluginRequest request) throws Exception {
        Map<String, Object> body = request.json();
        String id = Authz.str(request.query("id")).trim();
        if (id.isEmpty()) id = Authz.str(body.get("id")).trim();
        return service.setPublished(id, Authz.bool(body.get("published"))).detailView();
    }

    private Object upload(PluginRequest request) throws Exception {
        byte[] bytes = request.body(TimelineMedia.MAX_BYTES);
        try {
            return Map.of("url", media.upload(bytes));
        } catch (IllegalArgumentException e) {
            throw Web.badRequest(e.getMessage());
        }
    }
}
