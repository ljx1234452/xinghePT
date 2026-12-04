# xinghePT 工程协作

- 计划书统一存放在 `/Users/a1/Desktop/计划/`。在独立 worktree 开发和验证，按授权串行发布 `main`。
- `mall/` 是 Java 21、Spring Boot 4.0.10 后端和 Vue 前端。前端源码在 `mall/frontend/`，迁移在 `mall/src/main/resources/db/migration/`，部署入口见 [部署手册](docs/DEPLOY.md)。
- `mall/deploy/compose.yaml` 是 Caddy 反代拓扑，使用 `native` 转发头；`compose.test.yaml` 在 8818 提供直连服务，启用 Redis 会话并把同目录的 JAR 构建入镜像；`compose.local.yaml` 默认只对本机 8829 开放，使用 `demo` profile。
- 开发和发布使用 Docker 提供的工具链，构建不依赖宿主机 Node、npm 或 JDK。先在 `node:22-alpine` 运行 `npm ci --no-audit --no-fund`、`npm test`、`npm run build`，产出 `mall/frontend/dist`。再在 `maven:3.9-eclipse-temurin-21` 运行 `mvn -B clean test package`。Maven 将前端文件打入 JAR 的 `BOOT-INF/classes/static/`。
- 发布前运行 `scripts/build-release.sh`。隔离环境冒烟须收到 `/live.html`、`/digital.html` 和 `/orders.html` 的 HTTP 200 HTML，以及 `GET /api/shops` 的 HTTP 200 JSON 数组。覆盖现网包前须有匹配 commit 和 JAR 摘要的通过证明。
- 数字商品默认 `local_then_upstream`，本地库存足够时整单本地发货，库存不足时整单走上游。保持 `shop_payment_qr.image_hash = SHA2(image_url, 256)`。Flyway 迁移只增不改，交付页复用 `DigitalGuideView`。公开订单进度查单只读且限于公开字段白名单。
- 凭据与买家数据留在获授权的环境中。`.env`、`server-backup/`、密钥、真实订单号、手机号、卡密和查单凭证禁止提交或写入日志与测试资料。生产核对须事先获授权。
