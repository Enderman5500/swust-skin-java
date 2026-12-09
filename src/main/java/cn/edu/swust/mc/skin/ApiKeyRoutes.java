package cn.edu.swust.mc.skin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ApiKeyRoutes {
    private ApiKeyRoutes() {
    }

    public static void register(App app) {
        Web.Router router = app.router;

        router.get("/api/admin/api-keys/users", ctx -> {
            AuthUser operator = Auth.requirePermission(ctx, "system:user:view");
            if (isSuperAdmin(operator)) {
                ctx.ok(Map.of("items", Users.options(app.db, "ACTIVE")));
            } else {
                ctx.ok(Map.of("items", List.of(selfOption(operator))));
            }
        });

        router.get("/api/admin/api-keys/permissions", ctx -> {
            AuthUser operator = Auth.requirePermission(ctx, "system:user:view");
            String userId = Authz.str(ctx.query.get("userId")).trim();
            if (userId.isEmpty()) throw Web.badRequest("请选择用户");
            if (!isSuperAdmin(operator) && !operator.id.equals(userId)) {
                throw Web.forbidden("只能查看自己的 API 密钥权限");
            }
            AuthUser target = Authz.authUser(app.db,
                    app.db.one("SELECT * FROM users WHERE id = ?", userId));
            if (target == null) throw Web.notFound("用户不存在");
            List<Map<String, Object>> items = Roles.permissions(app.db).stream().map(item -> {
                Map<String, Object> copy = new LinkedHashMap<>(item);
                String code = Authz.str(item.get("code"));
                copy.put("granted", target.wildcard || target.permissions.contains(code));
                return copy;
            }).toList();
            ctx.ok(Map.of("items", items, "wildcard", target.wildcard));
        });

        router.get("/api/admin/api-keys", ctx -> {
            AuthUser operator = Auth.requirePermission(ctx, "system:user:view");
            List<Map<String, Object>> items = isSuperAdmin(operator)
                    ? ApiKeys.listAll(app.db)
                    : ApiKeys.listForUser(app.db, operator.id);
            ctx.ok(Map.of("items", items));
        });

        router.post("/api/admin/api-keys", ctx -> {
            AuthUser operator = Auth.requirePermission(ctx, "system:user:edit");
            Map<String, Object> body = ctx.json();
            AuthUser target = Authz.authUser(app.db,
                    app.db.one("SELECT * FROM users WHERE id = ?", Authz.str(body.get("userId")).trim()));
            if (target == null) throw Web.notFound("用户不存在");
            if (!isSuperAdmin(operator) && !operator.id.equals(target.id)) {
                throw Web.forbidden("只能为自己创建 API 密钥");
            }
            Integer days = body.get("expiresInDays") instanceof Number number ? number.intValue() : null;
            Map<String, Object> result = ApiKeys.create(app.db, app.config, target,
                    Authz.str(body.get("name")), Authz.str(body.getOrDefault("scope", "all")),
                    Users.stringList(body.get("permissions")), days);
            ctx.ok(result, 201);
        });

        router.delete("/api/admin/api-keys/:id", ctx -> {
            AuthUser operator = Auth.requirePermission(ctx, "system:user:edit");
            Map<String, Object> row = ApiKeys.row(app.db, ctx.param("id"));
            if (row == null) throw Web.notFound("API 密钥不存在");
            if (!isSuperAdmin(operator) && !operator.id.equals(Authz.str(row.get("user_id")))) {
                throw Web.forbidden("只能删除自己的 API 密钥");
            }
            ApiKeys.delete(app.db, ctx.param("id"));
            ctx.ok(Map.of("deleted", true));
        });
    }

    private static boolean isSuperAdmin(AuthUser user) {
        return user.roles.stream()
                .anyMatch(role -> "SUPER_ADMIN".equals(Authz.str(role.get("systemType"))));
    }

    private static Map<String, Object> selfOption(AuthUser user) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", user.id);
        item.put("username", user.username);
        item.put("nickname", user.nickname);
        return item;
    }
}
