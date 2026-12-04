# 星河商城构建、部署与回滚

## Compose 拓扑

文件均位于 `mall/deploy/`。下表来自仓库源码。

| 文件 | 暴露端口与用途 | Redis 会话 | mall 镜像 | 代理 |
| --- | --- | --- | --- | --- |
| `compose.yaml` | Caddy 80/443，商城 8818 留在 Compose 网络内 | 无 | `mall/Dockerfile` 分阶段构建前端和 JAR，最终为 Java 21 镜像 | Caddy 反代，显式 `native` |
| `compose.test.yaml` | `8818:8818`，测试及现网脚本所用拓扑 | `redis:7-alpine`，`redis-session`，会话 7 天 | 同目录预构建 JAR，经 `Dockerfile.test` COPY 为 `/app/mall.jar` | 直连，Compose 未配置转发头策略 |
| `compose.local.yaml` | `127.0.0.1:8829`，可用 `XINGHE_LOCAL_PORT` 改端口 | 无 | `mall/Dockerfile` 多阶段构建，`demo` profile | 本地直连 |

运维师的只读预检记录见 Orca 架构计划师事项 8 的 e63。记录确认了 `xinghe-prod` 的 SSH 别名、`sudo docker compose`、`/opt/xinghe-test/commerceai-0.1.0-SNAPSHOT.jar`、`backups/` 和 Flyway 核验方式。仓库中的 `compose.test.yaml` 给出 `mall`、`mysql`、`redis` 服务及构建配置。运行脚本时仍须通过 `sudo -n`、构建上下文、目录权限与当前 Flyway 状态门禁。

## 构建与冒烟

工具链在本机通过 Docker 运行。先用 `node:22-alpine` 执行 `npm ci --no-audit --no-fund && npm test && npm run build`，再用 `maven:3.9-eclipse-temurin-21` 执行 `mvn -B clean test package`。Maven 的资源配置将 `mall/frontend/dist` 放入 JAR 的 `BOOT-INF/classes/static/`，因此前端必须先构建。

```bash
scripts/build-release.sh
scripts/build-release.sh --commit HEAD --smoke-port 18818 --output-dir /tmp/xinghe-build
```

脚本使用指定提交的 `git archive`，工作树的未提交和未跟踪文件不参与打包。冒烟新建独立 Docker 网络和 MySQL 8.4，生成独立 root 与应用密码，以应用账号经 TCP 执行 `SELECT 1` 确认就绪。随后在 `127.0.0.1:18818` 启动 JAR，检查容器及端口归属、启动日志、三张 HTML 页及 `GET /api/shops`。HTML 与接口均需 HTTP 200，接口需返回 JSON 数组，允许空数组。

产物和 `release-smoke.env` 默认写入 `mall/target/`。构建开始失效旧证明，新证明只在验证通过后原子写入，绑定完整提交 SHA、JAR SHA-256、时间和测试口径。任何证明与文件不匹配的包均不可发布。`--skip-backend-tests` 适用于临时构建，证明会标记跳过，冒烟仍然强制。默认 Maven 命令会执行启用的测试，要求 `XINGHE_TEST_DB_PASSWORD` 的数据库集成测试由 JUnit 条件另行判断。

## 发布与恢复

脚本的本地及远端校验需要 Bash、Python 3、curl 和 SHA-256 工具。本地构建还需要 Git、Docker 和 OpenSSL。SSH 须已有受信任的 known_hosts 记录，远端须允许非交互 `sudo -n`。在授权发布窗口使用以下入口。

```bash
scripts/build-release.sh
scripts/deploy-prod.sh --dry-run
scripts/deploy-prod.sh
scripts/rollback-prod.sh --list
scripts/rollback-prod.sh --backup <备份文件名>
scripts/rollback-prod.sh
```

- 发布默认要求干净的 `main`、固定文件名的 JAR、当前 HEAD 的通过证明和匹配摘要。`--dry-run` 仅运行本地门禁，不调用 SSH 或 SCP。`--allow-non-main` 和 `--allow-skipped-backend-tests` 分别允许其对应的显式例外。回滚的 `--dry-run` 只验证本地参数。
- 发布、回滚和备份列表共用 `backups/.xinghe-deploy.lock`。失败时先核对持锁进程和容器。只有确认前一次任务已停止后，才可清理因强制终止留下的空锁目录。
- 发布先以当前磁盘 JAR 创建 `*.jar.<UTC时间>_<提交短SHA>_<旧包SHA前8位>_pre`，同秒重名追加序号。每份备份都有同名 `.meta`，记录 JAR SHA-256、Flyway rank、Flyway 版本和 UTC 创建时间。回滚先备份当前容器里的 JAR，后缀为 `_before_rollback`。
- 上传和回滚都使用部署目录中的独占临时文件，验摘要及权限后原子替换 JAR。运行 `sudo -n docker compose -f compose.test.yaml --env-file .env up -d --build mall`，从新容器校验 `/app/mall.jar` 的摘要，再检查本机 `/live.html` 和 `/api/shops` 以及 Flyway 成功状态。仅执行 `restart` 会继续使用旧镜像里的包。
- 全部验证通过后才轮转符合命名、元数据和摘要要求的 `_pre` 备份。按 UTC 时间、同名序号和文件名稳定倒序保留最近五份，可用 `--keep-backups 1..50` 调整。`_before_rollback`、符号链接、非 JAR 文件及手工备份保留。
- 构建或健康失败后，核对脚本汇报的磁盘 JAR 摘要、容器状态及可恢复的备份名。磁盘上的文件可能已经替换。回滚默认选择最新 `_pre`，也可显式指定。适用同一把锁和健康校验。

### Flyway 兼容边界

脚本通过应用账号只读查询 `flyway_schema_history` 的最高 `installed_rank`、版本及成功状态。回滚只有在目标 `.meta` 和当前成功记录的 rank、版本完全一致时才继续。缺失或损坏的元数据、查询失败、失败迁移、不同版本或 rank 都会阻止回滚。`--yes` 仅代替交互确认。schema 已升级时，按授权实施向前修复，或先验证并恢复兼容的数据库备份，再按发布流程恢复应用。替换 JAR 本身不会撤销 Flyway 迁移。

## 凭据与构建上下文

仓库中的 `compose.yaml` 和 `compose.test.yaml` 在 MySQL 容器内展开健康检查的 `--password` 参数。容器内具有进程可见权限的人员可能看到该参数，Docker 管理员也能读取容器环境。`compose.local.yaml` 使用 `mysqladmin ping`。发布脚本关闭 xtrace，只输出必要的状态，不打印环境、完整 Compose 配置、完整 inspect 或原始生产日志。Flyway 查询使用容器内独占的 0600 MySQL 客户端选项文件，命令退出即清理，密码不传入进程参数。

`mall/.dockerignore` 只适用于以 `mall/` 为上下文的源码构建。`Dockerfile.test` 的 Compose 上下文是部署目录，发布前由运维检查该目录的 `.dockerignore` 至少含如下排除规则，并确认没有取反规则重新纳入敏感文件。若有 `Dockerfile.test.dockerignore`，它会优先使用，须包含同样的排除。目录、JAR、Compose 及相关配置须为真实实体，部署目录和备份目录须限制写权限。

```dockerignore
.env
backups/
```

## 直连、反代与限流

源码中的 `PublicOrderLimit` 与 `LoginLimitFilter` 均取 `request.getRemoteAddr()`。Tomcat 的转发头策略决定受信代理之后记录的地址。Spring Boot 版本由 `mall/pom.xml` 固定为 4.0.10。

- **直连**保持 `SERVER_FORWARD_HEADERS_STRATEGY=none`。来自客户端的转发头不参与限流 IP 计算。
- **内网单层反代**使用 `SERVER_FORWARD_HEADERS_STRATEGY=native`。只允许代理连接 `mall:8818`，禁止公网绕过代理。由 Caddy 或 Nginx 覆写外来转发头，按代理真实连接生成可信头。
- **未来接入 CDN/WAF**时，按实际拓扑核验 `server.tomcat.remoteip.internal-proxies`。它是 Tomcat 受信内部代理地址的正则。若通过环境变量配置，按 Spring Boot 绑定规则验证候选 `SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES`，用实际运行配置测量真实客户端和伪造转发头两类请求的 `getRemoteAddr()` 与限流表现后再启用。也可由前置 Nginx 用限定 CDN 来源地址段的 `set_real_ip_from` 提取真实 IP，再向上游发出受控转发头。未来多跳拓扑和环境变量绑定仍待运行实测。[Spring Boot 4.0 反向代理文档](https://docs.spring.io/spring-boot/4.0/how-to/webserver.html#howto.webserver.use-behind-a-proxy-server)
