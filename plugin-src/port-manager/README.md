# 端口管理插件（port-manager）

只在皮肤站管理后台显示。读取主机监听端口，登记连续端口段（TCP/UDP），维护备注和“可用于 MC”标记。

## 构建

```bash
JAVA_HOME=/path/to/jdk-21 ../.tools/apache-maven-3.9.11/bin/mvn -q -DskipTests package
javac --release 21 -encoding UTF-8 -cp target/swust-skin.jar -d plugins/port-manager \
  $(find plugin-src/port-manager/src -name '*.java')
jar --create --file plugin-src/port-manager/port-manager-plugin.jar -C plugins/port-manager .
```

## 数据

- `data/plugin-data/port-manager/ports.json`：端口登记表。
- 端口管理的 `minecraft: true` 且包含 TCP 的记录，会共享给 `mc-server-panel` 自动分配。
- 主机运行 firewalld/ufw 时会在新增端口时尝试同步规则；未运行主机防火墙时，以系统监听和云安全组为准。
- 云服务器安全组（如阿里云）仍需要在云控制台放行；当前插件不会修改云安全组。

## 路由

`GET /api/plugins/port-manager/admin/ports`、`POST`、`PUT`、`DELETE`、`POST /admin/ports/firewall`。
