# 大事记插件（timeline）

将 YuDream 的大事记能力适配到当前 Java 皮肤站：公开时间轴、事件分类、Markdown 详情、图集、换届名单和发布状态。

## 构建

在仓库根目录执行（需要 JDK 21 和已构建的 `target/swust-skin.jar`）：

```bash
rm -rf plugins/timeline/cn
javac --release 21 -encoding UTF-8 \
  -cp target/swust-skin.jar \
  -d plugins/timeline \
  $(find plugin-src/timeline/src -name '*.java')

cd plugins/timeline
rm -f ../../plugin-src/timeline/timeline-plugin.jar
jar --create --file ../../plugin-src/timeline/timeline-plugin.jar .
```

Windows 下将 `find` 换成对应的源码列表，或直接使用 Git Bash。

## 安装

在管理后台「插件管理」上传 `plugin-src/timeline/timeline-plugin.jar`。也可以把 `plugins/timeline/` 整个目录放到站点的 `PLUGINS_DIR` 下，重启站点后自动扫描。

插件首次安装会自动创建 `plugin:timeline:use` 权限，并默认授予管理员、普通用户和访客，公开时间轴无需登录即可访问。

## 数据

- 事件数据库：`data/plugin-data/timeline/timeline.db`
- 上传图片：`data/plugin-data/timeline/media/`
- 删除事件不会删除已经上传的图片文件

## 路由

公开：

- `GET /api/plugins/timeline/events`
- `GET /api/plugins/timeline/events?id=<eventId>`
- `GET /api/plugins/timeline/media?file=<fileName>`

管理员：

- `GET/POST/PUT/DELETE /api/plugins/timeline/admin/events`
- `POST /api/plugins/timeline/admin/events/publish`
- `POST /api/plugins/timeline/admin/upload`

## 前端

- `client.mjs`：原生 ES Module，导出 `mount(root, ctx)`
- `timeline.css`：公开页与管理页样式，使用站点现有设计变量

公开页支持按类型筛选、时间轴年份分组、详情弹窗、Markdown 渲染、图集查看和换届名单；管理页支持搜索、状态/类型筛选、分页、编辑器、封面上传和图集上传。
