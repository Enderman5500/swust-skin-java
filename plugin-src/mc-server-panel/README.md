# 我的世界服务器面板（mc-server-panel）

管理后台专用的 Minecraft Java 实例管理器。端口来自 `port-manager` 共享登记表中标记为 MC 且包含 TCP 的端口。

## Docker 运行环境

实例默认通过 Docker 运行。宿主机需要：

- Docker Engine，且站点服务用户属于 `docker` 组
- 面板会按实例 Java 主版本自动选择 `swust-mc-jre:<major>` 基础镜像；本地存在对应 Temurin 镜像时会自动打 tag，没有时才从 `docker.m.daocloud.io/library/eclipse-temurin:<major>-jre` 拉取
- 没有匹配版本时，会复用任意已有的 `swust-mc-jre:*` 作为基础系统，因为运行时的 Java 始终从宿主机挂载

```bash
# 可选：手动准备某个 Java 版本的基础镜像
docker pull docker.m.daocloud.io/library/eclipse-temurin:21-jre
docker tag docker.m.daocloud.io/library/eclipse-temurin:21-jre swust-mc-jre:21
```

每个实例映射为独立容器，实例目录以读写卷挂载到容器 `/server`，所选 Java 目录以只读卷挂载到 `/opt/java`。容器只发布该实例登记的 TCP/UDP 端口。Docker 不可用时保留宿主机进程启动作为兼容回退。

## 构建

先构建核心 jar（包含内置 SFTP 与压缩包依赖）：

```bash
JAVA_HOME=/path/to/jdk-21 ../.tools/apache-maven-3.9.11/bin/mvn -q -DskipTests package
javac --release 21 -encoding UTF-8 -cp target/swust-skin.jar -d plugins/mc-server-panel \
  $(find plugin-src/mc-server-panel/src -name '*.java')
jar --create --file plugin-src/mc-server-panel/mc-server-panel-plugin.jar -C plugins/mc-server-panel .
```

## 数据

- `data/plugin-data/mc-server-panel/instances.json`：实例元数据。
- `data/plugin-data/mc-server-panel/instances/<id>/`：实例目录（服务端文件、世界、配置）。
- `data/plugin-data/mc-server-panel/backups/<id>/*.zip`：自动备份归档；独立于实例目录，避免备份被再次打包。
- `data/plugin-data/mc-server-panel/java/`：面板下载的 JRE。
- `data/plugin-data/mc-server-panel/sftp.json`：内置临时 SFTP 网关端口，默认 2222。
- `data/plugin-data/mc-server-panel/sftp-hostkey.ser`：SFTP 主机密钥。

## 说明

- 新建实例从已标记 MC 端口里按数字升序分配，并要求端口包含 TCP。
- `server.properties` 的 `server-port` 在创建、保存、编辑、上传和解压后以及启动前强制写回实例端口；后台配置界面只读。
- 文件管理单次最多 5 个并发上传，网页上传和下载上限分别为 300 MB / 512 MB；大文件可通过临时 SFTP 传输。
- 内置 SFTP 令牌在 10/30/60/120 分钟到期时自动失效并关闭会话。SFTP 网关使用单实例虚拟根目录，登录后只能看到该实例的 `/server` 文件；SFTP 端口需要在主机防火墙和云安全组放行。
- CPU 核心数在 Linux 上通过 `taskset` 绑定；最大内存会覆盖启动命令中的 `-Xmx`。修改运行中的实例参数会在下次启动生效。
- 自动备份按 30 分钟、1/3/6/12 小时、1/3/7/15/30 天的间隔打包实例目录全部文件；默认保留 3 份，可设为 1–10 份，超出后自动删除最旧归档。实例设置页可以查看、立即备份和下载历史备份。
- Java 下载使用 Eclipse Adoptium JRE；若运行环境 cacerts 不完整，会回退到系统 `curl`。
