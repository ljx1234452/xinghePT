# 星河商城服务平台

星河商城服务平台让商家经营自己的线上店铺，并为消费者提供购物和售后服务。

## 三端面向谁

| 入口 | 使用者 | 产品范围 |
| --- | --- | --- |
| A 端 · 平台管理 | 平台运营人员 | 开通、查看和管理店铺，管理商家的后台账号及状态 |
| B 端 · 商家后台 | 商家及其员工 | 管理本店的商品、库存、订单和售后工单 |
| C 端 · 消费者店铺 | 访客和消费者 | 浏览在售商品、下单、查询自己的订单、咨询客服和提交售后申请 |

前端负责展示页面、接收输入和反馈操作结果。后端验证身份和权限，按业务规则查询或写入数据库。比如商家点击「上架」时，前端发出请求并展示结果，Java 后端确认商品属于当前商家后更新状态。C 端查询店铺时，后端只返回该店已上架的商品。智能客服由 Python Agent 识别意图并调用 Qwen 基于业务查询结果生成答复，Java 提供当前顾客的订单快照并处理人工转接。

当前版本支持 A 端开通店铺、B 端管理商品、订单和售后，以及 C 端浏览、提交测试订单、查单、确认收货和申请售后。测试订单无需付款。已有青屿文具和山岚杂货保留原店铺编号和商品归属。

顾客从商品详情选款，点击「立即购买」并登录，填写收货信息后提交。顾客可在[我的订单](http://127.0.0.1:8819/orders.html#orders)查看物流、确认收货或为待发货订单填写原因并申请取消。商家在[订单管理](http://127.0.0.1:8819/live.html#orders)可以查看待审批订单并批准或驳回。审批期间暂停发货，批准后订单取消并回补库存，驳回原因会显示在顾客的订单详情里。

顾客可在[地址簿](http://127.0.0.1:8819/orders.html#addresses)新增、编辑或删除常用地址。结算时可选常用地址，也可临时填写。订单详情保留提交时的收货信息。商家可用「查看待发货」进入待发货列表，或粘贴完整订单号后直接打开订单详情。

[购物车](http://127.0.0.1:8819/orders.html#cart)按顾客账号保存，支持跨店加购和按店结算。同店勾选的商品合成一张订单，只有下单成功的条目会移出购物车。结算后 B、C 两端都能查看整单明细，取消待发货订单会回补每条明细的库存。新订单明细写入 `mall_order_line`，旧表 `mall_order_item` 的历史明细仍可读取。

已发货或已完成的订单可按商品明细申请售后。同一条明细同时只能有一张进行中的工单。商家在[售后管理](http://127.0.0.1:8819/live.html#after-sales)受理或驳回申请，受理后可记录处理结果。顾客在原订单查看进度和结果。

顾客打开[消息](http://127.0.0.1:8819/orders.html#support)后默认进入星河智能客服，可以查单、咨询政策和转人工。智能客服可新增对话、切换历史对话和删除当前对话。店铺页、商品详情和单店订单详情进入对应店铺的智能客服。商品和订单入口带入当前关联内容。店铺智能客服关闭或回复超时时，顾客可转接本店人工。售后工单入口直接打开店铺人工会话。顾客可选店铺发起新对话，商家可在[客服工作台](http://127.0.0.1:8819/live.html#support)向在本店下过单或咨询过的顾客发起对话。删除人工对话只影响操作方，收到对方的新消息后会重新显示。顾客导航中的「消息」会提示商家回复的未读数量。关联内容随消息保存，打开时使用商城原有的访问权限。

## 正式商城入口

Windows 启动脚本使用 8819，手动启动的默认端口为 8818。

访问根网址进入商家后台。已有 `?shop=` 链接会转到对应的消费者店铺。默认构建提供 `platform.html`、`live.html` 和 `orders.html`。

### A 端平台管理

首次启动时，从部署环境为后端提供 `XINGHE_PLATFORM_ADMIN_USERNAME` 和 `XINGHE_PLATFORM_ADMIN_PASSWORD`，再打开[平台管理](http://127.0.0.1:8819/platform.html)登录。管理员密码至少 12 个字符且最多 72 个 UTF-8 字节。初始化会保留已有管理员密码、店名和状态。

本地首次创建平台管理员时，可在 PowerShell 中输入凭证并启动新版商城。

```powershell
$platformCredential = Get-Credential -UserName 'platform-admin' -Message '设置星河商城平台管理员'
$env:XINGHE_PLATFORM_ADMIN_USERNAME = $platformCredential.UserName
$env:XINGHE_PLATFORM_ADMIN_PASSWORD = $platformCredential.GetNetworkCredential().Password
try {
    .\start-mall.cmd
} finally {
    Remove-Item Env:XINGHE_PLATFORM_ADMIN_PASSWORD
}
```

开通店铺后，页面展示首个商家账号、一次性临时密码以及 B、C 端入口。商家使用临时密码登录并设置新密码，再重新登录。同一个浏览器可以在不同标签页同时登录 A、B 两端，退出其中一端不会退出另一端。

### B 端商品管理

打开 [商家商品管理](http://127.0.0.1:8819/live.html)，使用平台开通店铺时创建的商家账号登录。每个账号管理所属店铺的商品、订单和售后。

商家登录后可点击右上角「修改密码」，输入当前密码并设置新密码。保存后，商家需要用新密码重新登录。

商品搜索、筛选、计数、排序和分页由后端处理。新增、编辑、商家预览、单件及批量上下架和缺货下架均已连接 Java 和 MySQL。商家预览可打开本店草稿，已上架商品可进一步打开公开详情。库存为 0 的商品保持公开，直至商家确认下架。

每家店独立从 1 开始为商品编号。编辑页可查看和复制编号，列表搜索框输入纯数字会精确匹配当前店铺的商品编号。桌面点击商品编号、商品、售价或库存表头切换升降序，窄屏可使用「排序」。商品链接和订单明细继续使用原有 UUID。

新增或编辑商品时可在「定价与库存」切换为「多款式」并添加最多 20 款。每款分别保存售价、库存和照片。列表显示最低至最高售价、款式数和库存总和。价格区间匹配任意一款的实际售价；仅部分款式缺货的商品仍按有货处理。

### C 端店铺

顾客可匿名打开平台为已营业店铺提供的 `/live.html#shop/<店铺编号>` 链接。店铺页支持搜索和「仅看有货」，从详情返回时恢复浏览位置。多款商品在目录显示价格区间，详情可切换款式并查看对应图片、售价和库存状态，也可复制商品链接。

联调请求位于 `frontend/src/design-p0/live-api.ts`。商家写操作携带 CSRF 令牌，修改现有商品时按版本校验。后端从登录会话确定店铺。勾选批量操作作用于当前页，缺货下架作用于本店全店已上架且库存为 0 的商品。批量接口每次接受最多 50 件，前端按确认时的商品和版本拆分提交。

## 构建与运行

需要 JDK 21、Node.js 22.12 或更新版本以及 MySQL 8.4。先创建 `xinghe_mall` 数据库和具有建表、读写权限的应用账号，再设置 `XINGHE_DB_HOST`、`XINGHE_DB_PORT`、`XINGHE_DB_NAME`、`XINGHE_DB_USER`、`XINGHE_DB_PASSWORD`。默认数据库地址为 `127.0.0.1:3306`。首次启动时，设置 `XINGHE_PLATFORM_ADMIN_USERNAME` 和 `XINGHE_PLATFORM_ADMIN_PASSWORD` 以创建平台管理员。部署凭证通过环境变量注入。

在项目根目录构建并运行正式包。

```sh
npm --prefix frontend ci
npm --prefix frontend run build
./mvnw clean package
java -jar target/commerceai-0.1.0-SNAPSHOT.jar
```

Windows PowerShell 可使用 `npm.cmd` 和 `.\mvnw.cmd` 执行相同的构建命令。默认服务地址为 `127.0.0.1:8818`。Spring Boot 启动时通过 Flyway 初始化或升级数据库，并为 Vue 页面与 API 提供同源访问。

默认启动只按部署配置创建平台管理员。升级之前用于演示的数据库时，已有店铺、商品、订单和账号会继续保留。对外部署前，在平台后台停用仍使用演示密码的账号，或重置其密码。

## Windows 本机快捷启动

双击项目根目录的 [start-mall.cmd](start-mall.cmd)。脚本会复用或启动本地 MySQL 和后端，按需构建最新启动包，然后打开 [商家后台](http://127.0.0.1:8819/live.html)。商城配置和数据使用现有 `XingheCommerce` 目录。配置在其他位置时可设置 `XINGHE_CONFIG_DIR`。后端启动日志位于 `target/xinghe-live.log` 和 `target/xinghe-live-error.log`。

### Redis 共享登录会话

Windows 启动脚本启用 `redis-session` 配置，需要一个已经运行的 Redis 服务。默认连接 `127.0.0.1:6379`，本机也可以使用在该端口运行的 Memurai。其他地址或认证信息可以通过 `SPRING_DATA_REDIS_HOST`、`SPRING_DATA_REDIS_PORT`、`SPRING_DATA_REDIS_USERNAME` 和 `SPRING_DATA_REDIS_PASSWORD` 配置。启动脚本会通过顾客会话接口验证会话能否写入。

多个后端实例使用同一个 Redis、数据库编号和 `spring.session.data.redis.namespace`，以及同一份商城 MySQL 数据。浏览器通过同一站点访问这些实例时，各实例都能用 `SESSION` Cookie 读取登录状态。会话默认闲置 30 分钟过期，A、B、C 三端各自保存认证状态。首次从 Tomcat 本地会话切换时，需要重新登录一次。

手动启动时，可以在 JAR 命令后加 `--spring.profiles.active=redis-session`。要在本机演示多实例，可在两个窗口使用相同配置启动同一个包，为其中一个指定 `--server.port=8821`，通过同一主机名访问两个端口。未启用此配置的手动运行和普通测试使用 Tomcat 本地会话。

### C 端商品查询缓存

`redis-session` 配置也启用公开商品列表和详情缓存。商品数据缓存 30 秒，单条 JSON 超过 1 MiB 时直接使用 MySQL 查询结果。每次仍检查店铺是否营业，展示的店名也来自 MySQL。商品新增、编辑、上下架、下单扣库存、取消回补库存和店铺启停会在数据库写入成功后让本店的缓存失效。访问其他店铺的缓存不受影响。

Redis 缓存不可读写时，商品查询可回 MySQL。旧缓存最多保留到有效期结束。不同 MySQL 环境共用同一 Redis 库时，应设置不同的 `XINGHE_CATALOG_REDIS_NAMESPACE`。结算仍使用 MySQL 的当前价格和库存校验。

## 智能客服 Agent

- Agent 启动环境设置 `MALL_AUTH_SECRET`，商城启动环境设置同一值的 `XINGHE_ASSISTANT_AUTH_SECRET`。商城默认访问 `http://127.0.0.1:8090`，可用 `XINGHE_ASSISTANT_BASE_URL` 覆盖。
- Agent 默认使用 Qwen，使用 `DASHSCOPE_API_KEY`、`DASHSCOPE_BASE_URL` 和 `DASHSCOPE_MODEL`。离线联调可显式设置 `MALL_SUPPORT_MODE=mock`。两种模式均调用 `POST /internal/mall/chat`。
- 商城启动时初始化智能客服表。从顾客端「消息」进入后输入「我的订单」，选中订单再询问发货或售后。服务不可用时，顾客消息仍保留，并可选择店铺转人工。Redis 会话模式下会沿用客服 SSE，其他本地运行模式使用轮询刷新。
- 店铺会话通过 `PUT /api/customer/assistant/threads/{id}?shopId=a` 创建，通过 `GET /api/customer/assistant/threads?shopId=a` 列出。发送与转接沿用现有接口，传入该会话的 `threadId` 即可使用绑定店铺。省略 `shopId` 的创建和列表属于平台总客服。
- 商家从 `/live.html#assistant` 开启或关闭本店智能客服。开启后，顾客可以查询本店订单，未发布店铺政策时由默认客服回答平台通用政策。商家可以编辑店铺政策，待草稿索引构建完成并试聊后发布。Python 默认将各版本索引保存在 `data/mall-policy/`，部署时可用 `MALL_POLICY_INDEX_DIR` 指定持久化目录。

开启实时查单时，在 Java 配置 `XINGHE_MALL_TOOLS_SECRET`，在 Agent 配置同值的 `MALL_TOOLS_SECRET`，并设置 `MALL_MCP_ENABLED=true`。本机 Agent 启动器会同时拉起默认监听 `127.0.0.1:8091` 的 MCP 服务。开启确认卡片时，再分别设置 Java 的 `XINGHE_MALL_ACTION_DRAFTS_ENABLED=true` 和 Agent 的 `MALL_ACTION_DRAFTS_ENABLED=true`。关闭确认卡片开关可暂停创建新卡片，已经发出的卡片仍可在有效期内处理。

## 现有数据库升级

首次切换 Flyway 前，暂停商城写入并备份目标库。核对已有库已经具备 `db/migration/V1__baseline.sql` 中的表和字段。启动应用时，Flyway 会在已有库的 `flyway_schema_history` 中登记基线 1，然后执行后续版本。空库会依次执行 V1 和后续版本。

`scripts/migrations/001` 至 `004` 为历史升级脚本。仅在仍缺少这些变更的老库上，先把备份恢复到独立测试库，按编号补齐缺失的历史变更并验证，再执行正式切换。Flyway 自动登记基线时会跳过 V1 的建表语句。

## 数字商品营业配置

商家在商品编辑页选择「数字商品」，配置分组、使用说明和规格交付方式。「数字发货」入口提供订单、收款与通知、本地卡密池。至少保存一个收款码后，买家可在公开商品详情下单。直充订单由店主核验充值结果后标记完成。

上游采购使用 `XINGHE_UPSTREAM_ENABLED`、`XINGHE_UPSTREAM_SHOP_ID`、`XINGHE_UPSTREAM_APP_ID`、`XINGHE_UPSTREAM_APP_KEY` 启用。店铺编号用于将余额账号绑定到对应店铺。商家在商品规格中绑定上游对接码，并核对规格选项和买家字段。

生产 Docker Compose 配置位于 `deploy/`。在目标服务器配置域名解析和 HTTP/HTTPS 入站访问，复制 `deploy/.env.example` 为 `deploy/.env` 后填入域名、前台店铺、数据库密码及初始管理员。已有数据库先备份并演练 Flyway V3/V4 升级。部署使用：

```sh
docker compose --env-file deploy/.env -f deploy/compose.yaml up --build -d
```

前台主页按 `XINGHE_STOREFRONT_SHOP` 跳转，商家入口为 `/live.html`，游客查单为 `/digital.html`。Caddy 在域名指向服务器后申请 HTTPS 证书。MySQL 数据和证书由 Docker 卷持久化。

## Java 测试

在项目根目录运行 `.\mvnw.cmd test` 可检查商品服务、表单校验和商家接口的权限。这组测试无需启动 MySQL。

数据库集成测试使用独立的 `xinghe_mall_test` 库，覆盖三端开通链路、首登改密、停用和恢复、旧会话失效、事务回滚，以及现有商品分页和批量操作。测试显式启用 `demo` profile 来准备所需店铺和账号，测试方法结束后会回滚业务数据。启动 MySQL 后，在 PowerShell 里运行：

```powershell
$testSettings = Join-Path $env:LOCALAPPDATA 'XingheCommerce/mysql-test.properties'
$env:XINGHE_TEST_DB_PASSWORD = (Get-Content -LiteralPath $testSettings -Raw).Trim().Split('=', 2)[1]
try {
    .\mvnw.cmd test
} finally {
    $env:XINGHE_TEST_DB_PASSWORD = $null
}
```

换一台电脑时，创建 `xinghe_mall_test` 和只在该库有建表、读写权限的 `xinghe_test` 账号，然后设置 `XINGHE_TEST_DB_PASSWORD`。测试默认连接本机 3307 端口，可以用 `XINGHE_TEST_DB_PORT` 指定其他端口。

## 本地 Demo 和交互原型

在项目根目录运行 `npm --prefix frontend run demo` 后，可在 `http://127.0.0.1:8820` 打开以下开发页面。独立 HTML 原型可通过对应命令生成到 `docs/`。

| 页面 | 开发地址 | 生成独立 HTML |
| --- | --- | --- |
| 商品 Demo | `/demo.html` | |
| 商家商品管理原型 | `/p0-design.html` | `npm --prefix frontend run design:products` |
| 平台管理原型 | `/platform-design.html` | `npm --prefix frontend run design:platform` |
| 顾客与订单原型 | `/orders-design.html` | `npm --prefix frontend run design:orders` |

这些页面使用浏览器中的模拟数据。若要联调真实后端上的演示店铺，先将 `XINGHE_DB_NAME` 指向专用演示库，再给 JAR 增加 `--spring.profiles.active=demo`。该 profile 创建两家演示店铺以及 `merchant-a` / `demo-a` 和 `merchant-b` / `demo-b`，保留已存在账号的密码和状态。
