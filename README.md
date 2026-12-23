# Seckill Platform

生产级 Java / Spring Boot 秒杀系统：支持高并发热点秒杀、异步落单、超时关单、库存一致性校验与自愈、可观测性、压测与单机 Docker Compose 部署。

- **技术栈**：Java 17、Spring Boot 3.2.5、MyBatis-Plus 3.5.5、MySQL 8、Redis 7（Lua + Stream）、Kafka 3.8（KRaft）、Nginx、Prometheus + Grafana、k6
- **目标形态**：`seckill-api`（无状态 API，可水平扩展）+ `seckill-worker`（事件中继、订单消费、定时补偿）双应用，共享 `seckill-core` 领域层
- **部署**：单台 VM 的 Docker Compose（核心 6 容器 + 可选 observability / loadtest profile）

> 50k+ QPS 的能力取决于机器规格与压测调优，单机部署是单点。代码按水平扩展设计，但**本仓库的 Compose 栈与 k6 压测尚未在真实 Docker 环境中执行验证**（开发环境无 Docker），详见文末「验证状态」。上线前请按 [docs/LOAD_TESTING.md](docs/LOAD_TESTING.md) 在目标机器上完成压测。

---

## 目录

- [架构](#架构)
- [快速开始](#快速开始)
- [核心流程](#核心流程)
- [API 一览](#api-一览)
- [配置](#配置)
- [可观测性](#可观测性)
- [压测](#压测)
- [测试](#测试)
- [运维与备份](#运维与备份)
- [生产上线检查清单](#生产上线检查清单)
- [已知限制与后续迭代](#已知限制与后续迭代)
- [文档索引](#文档索引)

---

## 架构

```
                      ┌─────────────────────────── 公网 ───────────────────────────┐
                      │                       Nginx (:80)                           │
                      │  IP 限流 / 连接数限制 / X-Request-Id / 隐藏 /actuator         │
                      └──────────────────────────────┬─────────────────────────────┘
                                                     │ HTTP keepalive
                              ┌──────────────────────▼───────────────────────┐
                              │              seckill-api  (无状态, 可多副本)       │
                              │  Spring Security + JWT (无状态)                  │
                              │  本地令牌桶限流 → Resilience4j 熔断 → Redis Lua    │
                              │  活动读缓存 Caffeine(2s)  管理端 /admin 需 ADMIN   │
                              └───────┬───────────────────────────────┬─────────┘
                                      │ 热路径: 一次 EVALSHA            │ 读写(仅中奖订单/管理操作)
                              ┌───────▼────────┐              ┌───────▼─────────┐
                              │   Redis 7      │              │   MySQL 8       │
                              │  库存/已售/路径  │              │  用户/商品/活动    │
                              │  元数据/限流     │              │  订单(唯一索引兜底) │
                              │  Stream outbox │              └───────▲─────────┘
                              │  AOF everysec  │                      │
                              │  noeviction    │                      │
                              └───────┬────────┘                      │
                                      │ XREADGROUP / XACK / XDEL       │ 落库(幂等)
                              ┌───────▼────────────────────────────────┴────────┐
                              │              seckill-worker (可多副本)            │
                              │  Relay: Redis Stream → Kafka (幂等生产者, 发送成功 │
                              │         才 XACK+XDEL, pending 重试与认领)          │
                              │  OrderCreateConsumer: 手动 ack, 重试3次→DLT       │
                              │  OrderDltConsumer: 无法落单则幂等回补库存/回滚     │
                              │  OrderTimeoutTask: Redisson 锁 + 超时未支付关单    │
                              │  OrderReconcileTask: 取消回滚补偿 + 一致性审计     │
                              │  StockMetricsTask: 剩余库存指标                   │
                              └───────────────────────┬────────────────────────┘
                                                      │
                                        ┌─────────────▼─────────────┐
                                        │  Kafka (KRaft 单 broker)   │
                                        │  seckill.order.create.v1  │
                                        │  ...v1.DLT                │
                                        └───────────────────────────┘

  observability profile: Prometheus (scrape api:8080 / worker:8081 /actuator/prometheus) → Grafana
```

**关键设计（为什么不会超卖、不会少单）**

1. **热点路径完全原子化**：`seckill_execute.lua` 在一次 Redis 调用内完成「校验并消费一次性 path → 用户级固定窗口限流 → 校验活动窗口（Redis 服务端 TIME）→ 重复购买检查 → 售罄快速拒绝 → 扣库存 → 记录已购用户 → `XADD` 订单事件到 Redis Stream」。库存扣减与事件入队在同一 Lua 中持久化到同一个 AOF，**不存在"扣了库存但消息丢了"的窗口**。
2. **库存只认 Redis**：数据库不承载热点扣减；`t_seckill_order` 的 `UNIQUE(user_id, activity_id)` 作为防重复最终兜底。
3. **Outbox 中继**：worker 用 consumer group 读 Stream，Kafka 确认成功后才 `XACK` + `XDEL`；失败留在 PEL 重试，其他 worker 认领空闲超时条目；毒丸消息（如字段缺失/无法解析）进 Kafka DLT。
4. **消费幂等**：订单消费以 `(user_id, activity_id)` 唯一键 + 活动状态校验保证幂等；重复消息直接跳过。
5. **补偿闭环**：无法创建订单的事件进入 DLT 后由 `OrderDltConsumer` 幂等回补 Redis 库存（`seckill:released:{activityId}` 去重）；用户取消或超时未支付时条件 SQL 更新订单并回补库存，失败由 `OrderReconcileTask` 周期补偿；同任务审计 `剩余库存 + 有效订单数 == 初始库存` 并暴露指标/告警。
6. **取消/超时不再允许复购**：用户取消和超时关单保留 `sold` 集合成员（避免同活动反复占库存）；DLT 回滚则移除成员允许重试。
7. **全链路可运维**：Prometheus 指标、Grafana 面板、Alert 规则、traceId 透传（Nginx → API → 日志）、结构化日志、幂等启停、备份/恢复脚本、冒烟测试。

更详细的状态机、Lua 契约、失败模式分析见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)；架构拓扑、全链路泳道、取消/超时/异常补偿时序图见 [docs/diagrams.md](docs/diagrams.md)。

---

## 快速开始

### 前置条件

- Docker Engine 24+ 与 Docker Compose v2（`docker compose version`）
- 建议至少 4 vCPU / 8 GB RAM / 20 GB 磁盘（仅运行栈，不含压测）；50k QPS 目标建议 16 vCPU+ / 32 GB+，见压测文档
- 本机验证单元测试需要：JDK 17、Maven 3.8+（`scripts/test-lua.sh` 另需 `redis-server`）

### 一键启动

```bash
cd /root/seckill-platform
cp .env.example .env          # 或运行 ./scripts/init-env.sh 自动生成随机密钥（推荐）
./scripts/init-env.sh         # 生成随机 MySQL/Redis/JWT/管理员/Grafana 密码，写入 .env（权限 600）

docker compose up -d --build  # 首次构建镜像 + 启动 mysql, redis, kafka, api, worker, nginx
docker compose ps             # 等待 api / worker / nginx 变为 healthy
python3 scripts/smoke_test.py # 端到端冒烟：登录、建商品/活动、预热、秒杀、支付、取消、校验一致性
```

启动后可访问：

- API 入口：`http://<host>:$HTTP_PORT`（默认 80，走 Nginx）
- 健康检查（仅内部网络）：`api:8080/actuator/health`、`worker:8081/actuator/health`
- 观测：`docker compose --profile observability up -d` 后，浏览器/SSH 隧道访问 `http://127.0.0.1:3000`（Grafana，`admin` / `.env` 中 `GRAFANA_ADMIN_PASSWORD`）与 `http://127.0.0.1:9090`（Prometheus）

首次启动时：

- Flyway 在 MySQL 上自动执行 `V1__init_schema.sql` 建表。
- `AdminInitializer` 根据 `ADMIN_USERNAME` / `ADMIN_PASSWORD` 幂等创建管理员（密码 BCrypt 存储）。
- 演示数据默认**不加载**。仅演示环境可在首次启动前于 `.env` 设置 `FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed`（创建 `user1..user5`，密码 `123456`，5 个商品与 3 个活动——**切勿用于生产**）。

### 手动体验流程

```bash
BASE=http://localhost

# 1) 管理员登录
ADMIN_TOKEN=$(curl -s -X POST $BASE/user/login -H 'Content-Type: application/json' \
  -d "{\"username\":\"${ADMIN_USERNAME:-admin}\",\"password\":\"$ADMIN_PASSWORD\"}" | jq -r .data.token)

# 2) 创建商品
GOODS_ID=$(curl -s -X POST $BASE/admin/goods -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"goodsName":"Demo Phone","goodsTitle":"限时秒杀","goodsPrice":1999.00}' | jq -r .data.id)

# 3) 创建活动（时间为 Asia/Shanghai 本地时间 yyyy-MM-ddTHH:mm:ss）
curl -s -X POST $BASE/admin/activities -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"goodsId\":$GOODS_ID,\"seckillPrice\":999.00,\"stockCount\":10,\"startTime\":\"$(TZ=Asia/Shanghai date -d '-1 min' +%Y-%m-%dT%H:%M:%S)\",\"endTime\":\"$(TZ=Asia/Shanghai date -d '+1 hour' +%Y-%m-%dT%H:%M:%S)\"}"

# 4) 预热活动（DRAFT -> PREHEATED，初始化 Redis 库存）
curl -s -X POST $BASE/admin/activities/1/preheat -H "Authorization: Bearer $ADMIN_TOKEN"

# 5) 注册并登录普通用户
curl -s -X POST $BASE/user/register -H 'Content-Type: application/json' \
  -d '{"username":"alice001","password":"Passw0rd!23","nickname":"Alice"}'
USER_TOKEN=$(curl -s -X POST $BASE/user/login -H 'Content-Type: application/json' \
  -d '{"username":"alice001","password":"Passw0rd!23"}' | jq -r .data.token)

# 6) 获取一次性 path → 执行秒杀
PATH_TOKEN=$(curl -s $BASE/seckill/path/1 -H "Authorization: Bearer $USER_TOKEN" | jq -r .data.path)
curl -s -X POST $BASE/seckill/$PATH_TOKEN/execute -H "Authorization: Bearer $USER_TOKEN" \
  -H 'Content-Type: application/json' -d '{"activityId":1}'

# 7) 轮询结果，拿到订单后模拟支付
curl -s $BASE/seckill/result/1 -H "Authorization: Bearer $USER_TOKEN"
curl -s -X POST $BASE/order/pay/<orderId> -H "Authorization: Bearer $USER_TOKEN"
```

完整接口与错误码见 [docs/API.md](docs/API.md)。

---

## 核心流程

1. **预热**：`POST /admin/activities/{id}/preheat` 用条件更新把活动从 `DRAFT(0)` 原子改为 `PREHEATED(1)`，仅一个节点初始化 Redis：`stock`、`meta{startAt,endAt,expireAt}`，全部设置 `expireAt = endAt + SECKILL_RESERVATION_GRACE_DAYS`（默认 7 天）过期。
2. **获取 path**：`GET /seckill/path/{activityId}` 校验活动已预热且处于售卖窗口，生成随机 token 写入 `seckill:path:{activityId}:{userId}`（TTL 30s，一次性）。
3. **秒杀**：`POST /seckill/{path}/execute` → 网关本地令牌桶（默认 5000/s/实例）→ 熔断器 → Redis Lua。返回值映射为 HTTP 状态与 `code`：
   - `1` 成功 → `200 {code:200, data:{eventId, state:"QUEUING", activityId}}`
   - `0` 售罄 → `409 / 4006`；`-1` 重复购买 → `409 / 4007`；`-2` 非法 path → `403 / 4003`；`-3` 限流 → `429 / 4008`；`-4` 未开始 → `409 / 4004`；`-5` 已结束 → `409 / 4005`；`-6` 未预热/运行态缺失 → `409 / 4022`
   - 注意顺序：path 一旦通过校验即被消费；限流计数在窗口/重复检查之前递增（防止恶意探测）。
4. **结果查询**：`GET /seckill/result/{activityId}` 查询当前用户在该活动下的订单；未落库但已成功预占返回 `QUEUING`，无预占且无订单返回 `NOT_RESERVED`，有订单返回 `ORDER_CREATED` + 订单详情。
5. **异步入单**：worker Relay 把 Stream 事件转发到 Kafka `seckill.order.create.v1`（key = `activityId:userId`，默认 12 分区）；`OrderCreateConsumer` 手动 ack 落库（唯一键幂等）。可重试异常重试 3 次（间隔 1s）后进 DLT。
6. **支付/取消**：模拟支付 `POST /order/pay/{id}`（`0→1` 条件更新）；用户取消 `POST /order/cancel/{id}`（`0→2` 条件更新后回补 Redis 库存，`seckill:released:{activityId}` 保证幂等）；超时未支付由 `OrderTimeoutTask` 每 30s 扫描关单并回补。
7. **对账与自愈**：`OrderReconcileTask` 每分钟补偿「已取消但库存未释放」的订单，并审计已预热活动的 `剩余库存 + 有效订单数 == 初始库存`，不一致暴露 `seckill_consistency_mismatches` 指标并告警。

**错误响应信封**：`{"code":4006,"message":"商品已售罄","data":null,"timestamp":"...","success":false}`；Nginx 边缘限流直接返回 `429 {"code":4008,...}`（无 timestamp）。

---

## API 一览

所有接口前缀为 `/`，请求/响应 `application/json`，除注册/登录/商品与活动只读接口外均需 `Authorization: Bearer <JWT>`。

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/user/register` | 公开 | 注册（用户名 3-32 位字母数字下划线；密码 8-72） |
| POST | `/user/login` | 公开 | 登录，返回 JWT（默认 2h）与用户信息 |
| GET | `/user/info` | 登录 | 当前用户信息 |
| GET | `/goods/list`、`/goods/{id}` | 公开 | 商品列表/详情 |
| GET | `/activity/list`、`/activity/{id}` | 公开 | 活动列表/详情（2s 本地缓存，管理操作会失效） |
| POST | `/admin/goods` | ADMIN | 创建商品 |
| POST | `/admin/activities` | ADMIN | 创建活动（DRAFT） |
| POST | `/admin/activities/{id}/preheat` | ADMIN | 预热单个活动（幂等） |
| POST | `/admin/activities/preheat-pending` | ADMIN | 预热所有未结束的 DRAFT 活动 |
| POST | `/admin/activities/{id}/end` | ADMIN | 立即结束活动（Redis 先结束，DB 后更新，可重试） |
| GET | `/admin/activities/{id}/stats` | ADMIN | 初始/剩余库存、已售集合大小、订单计数、是否一致 |
| GET | `/seckill/path/{activityId}` | 登录 | 获取一次性秒杀 path（TTL 30s） |
| POST | `/seckill/{path}/execute` | 登录 | 秒杀热路径 |
| GET | `/seckill/result/{activityId}` | 登录 | 查询秒杀结果/订单 |
| GET | `/order/{orderId}` | 登录（本人或 ADMIN） | 订单详情 |
| POST | `/order/pay/{orderId}` | 登录（本人） | 模拟支付 |
| POST | `/order/cancel/{orderId}` | 登录（本人） | 取消未支付订单并回补库存 |
| GET | `/actuator/health`、`/actuator/prometheus` 等 | 仅内部网络 | 健康探针与指标（Nginx 屏蔽 `/actuator/`） |

完整请求/响应示例与错误码表见 [docs/API.md](docs/API.md)。开启 Swagger UI：在 `.env` 设置 `API_DOCS_ENABLED=true`（生产建议保持 `false`）。

---

## 配置

全部配置通过环境变量注入，模板见 [.env.example](.env.example)。`scripts/init-env.sh` 会为以下必填密钥生成随机值：

| 变量 | 说明 |
|---|---|
| `MYSQL_ROOT_PASSWORD` / `MYSQL_PASSWORD` | MySQL root 与业务账号密码 |
| `REDIS_PASSWORD` | Redis `requirepass`（同时用于健康检查与备份脚本） |
| `JWT_SECRET` | HS256 密钥，**至少 32 字节**（脚本生成 64 字符 base64） |
| `ADMIN_PASSWORD` | 初始管理员密码（≥8 位，BCrypt 存储；启动时幂等创建） |
| `GRAFANA_ADMIN_PASSWORD` | Grafana 管理员密码 |

常用调优项（均可选，带默认值）：

| 分组 | 变量 | 默认 | 说明 |
|---|---|---|---|
| 边缘 | `HTTP_PORT` | `80` | Nginx 对外端口 |
| 边缘 | `NGINX_IP_RATE` / `NGINX_IP_BURST` / `NGINX_CONN_PER_IP` | `100r/s` / `200` / `200` | 按客户端 IP 的限流/连接数 |
| API | `TOMCAT_MAX_THREADS` | `200` | 每实例请求线程数 |
| API | `DB_POOL_MAX` / `REDIS_POOL_MAX_ACTIVE` | `50` / `64` | API 连接池 |
| API | `SECKILL_LOCAL_RATE_LIMIT` | `5000` | 每实例每秒准入上限（Resilience4j） |
| API | `SECKILL_USER_RATE_LIMIT` / `SECKILL_USER_RATE_WINDOW_MS` | `5` / `1000` | 用户+活动级固定窗口（Lua 内） |
| API | `SECKILL_PATH_TTL_SECONDS` | `30` | 一次性 path 有效期 |
| API | `SECKILL_ACTIVITY_CACHE_TTL_SECONDS` | `2` | 活动读缓存 TTL |
| API | `SECKILL_RESERVATION_GRACE_DAYS` | `7` | Redis 运行态在 `endAt` 之后的保留天数 |
| API | `SECKILL_CB_*` | 见 `.env.example` | Redis 调用熔断器参数（失败率/慢调用率/窗口/半开探测） |
| API | `JWT_EXPIRATION_MS` / `JWT_ISSUER` | `7200000` / `seckill-platform` | JWT 有效期/签发者 |
| API | `CORS_ALLOWED_ORIGINS` | 空 | 逗号分隔的浏览器跨域白名单；空表示仅同源 |
| Worker | `SECKILL_RELAY_POLL_MS` / `BATCH_SIZE` / `MAX_BATCHES` | `50` / `200` / `20` | Relay 轮询节奏与单次批量 |
| Worker | `SECKILL_RELAY_CLAIM_MIN_IDLE_MS` / `CLAIM_INTERVAL_MS` | `60000` / `30000` | pending 条目认领阈值/频率 |
| Worker | `SECKILL_KAFKA_PARTITIONS` / `REPLICAS` | `12` / `1` | 订单主题分区/副本（单机 KRaft 为 1） |
| Worker | `SECKILL_KAFKA_CONSUMER_CONCURRENCY` | `3` | 订单消费并发线程（≤分区数；多副本时每副本并发合计 ≤ 分区数） |
| Worker | `SECKILL_PAYMENT_TIMEOUT_MINUTES` | `30` | 未支付超时关单时间 |
| Worker | `SECKILL_TIMEOUT_SCAN_INTERVAL_MS` / `RECONCILE_INTERVAL_MS` / `STOCK_METRICS_INTERVAL_MS` | `30000` / `60000` / `10000` | 定时任务周期 |
| Worker | `DB_POOL_MAX_WORKER` / `REDIS_POOL_MAX_ACTIVE_WORKER` | `30` / `64` | Worker 连接池 |
| Redis | `REDIS_MAXMEMORY` | `2gb` | `maxmemory`，策略固定 `noeviction`（**不可改为淘汰策略**） |
| Kafka | `KAFKA_HEAP_OPTS` / `KAFKA_LOG_RETENTION_HOURS` | `-Xmx512M -Xms512M` / `72` | Broker 堆与日志保留 |
| 观测 | `OBS_BIND` / `PROMETHEUS_PORT` / `GRAFANA_PORT` | `127.0.0.1` / `9090` / `3000` | 观测端口默认只绑定本机，经 SSH 隧道访问 |

> **重要**：Redis 必须保持 `maxmemory-policy noeviction`。淘汰 `stock` / `sold` / `meta` 会导致超卖或状态错乱。内存不足时应扩容 Redis，而不是改淘汰策略。
>
> 时区：所有容器 `TZ=Asia/Shanghai`，MySQL `default-time-zone=+08:00`，活动时间字段为不带时区的本地时间 `yyyy-MM-ddTHH:mm:ss`。

---

## 可观测性

```bash
docker compose --profile observability up -d
ssh -L 3000:127.0.0.1:3000 -L 9090:127.0.0.1:9090 <user>@<host>
# 打开 http://localhost:3000  →  Dashboard "Seckill Platform Overview"
```

- **Prometheus**（`deploy/prometheus/prometheus.yml`）每 5s 抓取 `api:8080/actuator/prometheus` 与 `worker:8081/actuator/prometheus`。
- **Grafana** 预置数据源与仪表盘 `deploy/grafana/dashboards/seckill-overview.json`：请求结果速率（success / sold_out / duplicate / rate_limited / ...）、API QPS 与 P95、秒杀接口 P50/P95/P99、订单创建结果、Stream 积压与 Pending、各活动剩余库存、熔断/一致性/回滚失败、JVM 堆、取消速率、HTTP 状态码。
- **告警规则**（`deploy/prometheus/alerts.yml`，Prometheus 自身评估；如需通知请在 Prometheus 侧接 Alertmanager 或改用 Grafana Alerting）：API/Worker 掉线、5xx 比例 >5%、熔断打开、一致性异常 >0、Stream 积压/待确认过多、取消回滚失败、事件进 DLT、有预占成功但 5 分钟无订单落库。

关键自定义指标：

| 指标 | 来源 | 含义 |
|---|---|---|
| `seckill_requests_total{result}` | API | 秒杀热路径结果计数（success、sold_out、duplicate、rate_limited、invalid_path、not_started、ended、not_ready、system_busy、circuit_open） |
| `seckill_requests_success_total` / `seckill_requests_rejected_total` | API | 成功/拒绝总量 |
| `seckill_circuit_open` | API | Redis 熔断是否打开（1/0） |
| `seckill_orders_total{outcome}` | Worker | 落单结果：created / duplicate / skipped_not_reserved |
| `seckill_relay_stream_length` / `seckill_relay_stream_pending` | Worker | Stream 长度与 PEL 待确认数 |
| `seckill_consistency_mismatches` | Worker | 一致性异常活动数 |
| `seckill_orders_canceled_total{trigger}` | Worker/API | 订单取消（user / timeout） |
| `seckill_orders_rollback_failed_total{trigger}` | Worker/API | 取消后回补库存失败次数 |
| `seckill_dlt_processed_total{outcome}` | Worker | DLT 补偿处理结果 |
| `seckill_stock_remaining{activityId}` | Worker | 已预热活动剩余库存 |
| `seckill_relay_events_total{outcome}` | Worker | Relay 转发结果：forwarded / failed / poison_sent_to_dlt |

日志为 JSON 行（logback），带 `traceId`（取 `X-Request-Id`，无则生成，响应头回传），可用 `docker compose logs api worker | jq` 过滤。

告警处置步骤见 [docs/RUNBOOK.md](docs/RUNBOOK.md)。

---

## 压测

```bash
# 1) 启动核心栈（若尚未启动）
docker compose up -d --build

# 2) 运行 k6 热路径压测（compose 网络内直连 api:8080；可设 BASE_URL=http://nginx 走边缘）
RATE=2000 DURATION=30s STOCK=1000 PAY_RATE=0.8 ./scripts/loadtest.sh

# 3) 打开观测面板观察，或先执行 docker compose --profile observability up -d
```

k6 脚本（`loadtest/seckill.js`）用 `JWT_SECRET` 本地签发合成用户 JWT（每个迭代唯一 userId），不需要注册大量真实用户；每轮执行「获取 path → execute → 若成功则轮询结果 → 按 `PAY_RATE` 支付」，并输出 `seckill_success_total`、`seckill_rejected_total`、`seckill_execute_duration`、`order_create_wait_ms` 等指标。阈值：5xx/网络错误 <1%、execute P95 < 300ms、P99 < 800ms、P95 落单等待 < 5s。

**关于 50k+ QPS**：本仓库提供的是可水平扩展的架构与压测方法，**不是单机免调优即可达到 50k QPS 的承诺**。单 VM 上 Nginx、API JVM、Redis、MySQL、Kafka 共享 CPU/内存/网卡，且任意组件故障都会导致整体不可用；50k QPS 通常需要高主频多核机器、多副本 API、Redis 独占/分片、以及充分的内核与 JVM 调优，压测客户端也需要独立机器或分布式 k6。容量估算、调优顺序、观测指标与瓶颈分析见 [docs/LOAD_TESTING.md](docs/LOAD_TESTING.md)。

---

## 测试

```bash
# 单元测试（JUnit 5 + Mockito + AssertJ；不需要 MySQL/Redis/Kafka）
mvn -B -ntp test

# 真实 Redis Lua 集成测试（自动启动临时 redis-server 在 16399 端口，结束后清理）
./scripts/test-lua.sh
```

覆盖要点：

- `seckill-common`：`Result` 信封序列化/错误码。
- `seckill-core`：`OrderService`（落单幂等、支付/取消/超时状态机、回补与 DLT 补偿）、`ActivityService`（预热并发/拒绝/回滚、结束、统计一致性）、`SeckillReservationService`（Lua 返回值映射、运行时缺失、预热拒绝、结束）。
- `seckill-core` 集成测试（`SeckillReservationIntegrationTest`，需 `SECKILL_IT_REDIS=true`）：真实 Lua 的原子性/幂等/限流/窗口/回滚，以及 120 并发抢 10 库存恰好 10 成功、110 售罄、Stream 恰好 10 条事件。
- `seckill-api`：`SeckillAppService`（本地限流、熔断、错误映射、结果查询）、`JwtUtil`（HS256 生成/解析、外部签发 token 校验、弱密钥拒绝）。

**本次交付前已在本机实际执行的结果**（详见文末）：
- `mvn -B test`：common 3 + core 42 + api 21，共 66 个单元测试全部通过（IT 未开启时跳过）
- `./scripts/test-lua.sh`（真实 `redis-server`）：3/3 通过

CI（`.github/workflows/ci.yml`）在 GitHub Actions 上还会：用 Redis service 跑 Lua 集成测试、`docker compose config -q` 校验、`nginx -t` 渲染校验、构建 `seckill-api` 与 `seckill-worker` 镜像。

---

## 运维与备份

```bash
make help                 # 查看全部目标
make up                   # 等价于 docker compose up -d --build
make logs                 # 跟踪 api + worker 日志
make preheat-pending      # 预热所有 DRAFT 活动
make backup               # 备份 MySQL dump + Redis AOF 快照 → backups/<timestamp>/
make restore BACKUP=backups/<timestamp> [YES=1]

# 常用诊断
docker compose ps
docker compose exec redis redis-cli INFO persistence
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group seckill-order-worker
curl -s http://127.0.0.1:3000/... # 或经 SSH 隧道看 Grafana
```

- **升级**：`git pull` → `docker compose up -d --build api worker`（Nginx 配置变更再带上 `nginx`）。Flyway 迁移只增不改。
- **回滚**：镜像按 `image: seckill-api:1.0.0` 固定版本，生产发布前请打不可变 tag；回滚即切回上一 tag 并 `docker compose up -d --no-build api worker`。若新版本包含破坏性 DB 迁移，需先恢复备份（见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)）。
- **备份恢复演练**：`make backup` → `make restore BACKUP=...`，步骤与注意事项见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md#备份与恢复演练)。

详细部署步骤、升级回滚、故障排查与演练见：
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)
- [docs/RUNBOOK.md](docs/RUNBOOK.md)

---

## 生产上线检查清单

- [ ] `.env` 由 `scripts/init-env.sh` 生成并妥善保管，权限 600；未提交到 Git
- [ ] `JWT_SECRET` ≥ 32 字节且与任何环境不同；`ADMIN_PASSWORD` 强密码并在首次登录后修改（修改方式见部署文档）
- [ ] `API_DOCS_ENABLED=false`；`.env` 中未启用 `db/seed` 演示数据；演示账号 `user1..user5` 不存在
- [ ] 防火墙仅暴露 `HTTP_PORT`（建议前置云 LB/TLS 终结或配置 HTTPS），MySQL/Redis/Kafka/API/Worker 端口不对外；`OBS_BIND=127.0.0.1` 并通过 SSH 隧道访问
- [ ] Docker 日志轮转（compose 已配置 json-file 20m×5）与磁盘监控就绪；`backups/` 定时备份到异地
- [ ] 活动在开始前完成预热（`POST /admin/activities/{id}/preheat` 或 `preheat-pending`），并用 `GET /admin/activities/{id}/stats` 确认 `ready=true`、`remainingStock=stockCount`
- [ ] 在目标机器上用 k6 完成阶梯压测并记录基线；针对机器规格调整 `TOMCAT_MAX_THREADS`、API 副本数、连接池、`REDIS_MAXMEMORY`、`KAFKA_HEAP_OPTS`
- [ ] Prometheus 告警接入了通知渠道（Alertmanager 或 Grafana Alerting）；确认 API/Worker/Redis/MySQL/Kafka 掉线、一致性异常、Stream 积压告警可达
- [ ] 验证备份脚本与恢复演练；保留期与异地副本策略明确
- [ ] 了解单机单点风险：Redis/MySQL/Kafka 任一故障均影响业务；生产建议至少将 MySQL、Redis、Kafka 迁移为托管或独立高可用部署（代码无需改动，仅改环境变量）

---

## 已知限制与后续迭代

**当前限制**

- 单机 Compose 为单点部署，无 HA；Kafka 单 broker / 单副本（`SECKILL_KAFKA_REPLICAS=1`）。
- 支付为模拟（无真实支付渠道与回调对账）；无退款/售后/风控/验证码/实名等业务功能。
- 管理员密码通过环境变量初始化；修改密码暂需直接更新数据库 BCrypt 哈希并重启，未提供管理员改密接口。
- Redis 运行态在活动结束后保留 `SECKILL_RESERVATION_GRACE_DAYS` 天作为审计与补偿窗口，到期自动过期；`sold`/`released` 集合随之清理。
- 单个 API 实例的本地限流是每实例准入上限，不是全局配额；Nginx IP 限流对 NAT 后大量用户可能过严，需按实际调整或改到 LB/WAF。
- 未做 HTTPS 证书自动化（建议云 LB/证书或自行加 Caddy/Nginx TLS）。
- 未做 Redis Cluster/分片；活动库存 key 是热点 key，单 Redis 主线程上限是本设计的核心容量边界（单实例通常 8–15 万 ops/s 级简单命令，实际以目标机器压测为准）。
- 活动读接口每 2s 缓存，新建/预热/结束会主动失效；其他实例最多延迟 2s 可见。

**建议迭代方向**

1. 按活动做 Redis Cluster hash tag 分片或热点活动分桶（如 `stock:{activityId}:shardN`），突破单 key 热点上限。
2. 独立压测环境 + 阶梯压测（500 → 2k → 5k → 10k → 20k+ QPS）产出基准报告与容量规划；需要 50k+ 时增加 API 副本与多个 Nginx/LB，Redis/Kafka 独立部署，k6 分布式。
3. 接入真实支付、订单履约与对账；增加优惠券、限购规则、风控与验证码。
4. 接入 OpenTelemetry / 链路追踪与集中日志（Loki/ELK）；Prometheus → Alertmanager → IM/电话通知。
5. API 多副本时把 Nginx upstream 扩展为服务发现/多副本 `server` 列表或使用独立 LB；Redis 运行态审计报表与活动结束后归档。
6. 完善管理员改密、操作审计日志、限流黑名单与全局分布式限流。

---

## 文档索引

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)：系统架构、状态机、Redis 数据结构与 Lua 契约、可靠性/一致性模型、扩容思路
- [docs/diagrams.md](docs/diagrams.md)：三张核心图（系统架构与部署拓扑、秒杀全链路业务泳道、取消/超时/异常补偿时序）
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)：环境准备、部署、升级/回滚、备份/恢复演练、安全加固、排障
- [docs/RUNBOOK.md](docs/RUNBOOK.md)：告警含义与处置手册、常见故障演练步骤
- [docs/LOAD_TESTING.md](docs/LOAD_TESTING.md)：k6 用法、指标解读、50k+ QPS 容量规划与调优清单
- [docs/API.md](docs/API.md)：接口详情、错误码、curl 示例

## 验证状态（如实说明）

本仓库在无 Docker 的开发机上完成，已实际验证与未验证项如下：

| 项目 | 状态 | 说明 |
|---|---|---|
| `mvn -B -ntp test`（单元测试） | ✅ 已通过 | common 3 + core 42 + api 21 = 66 个测试（Lua 集成测试在未设 `SECKILL_IT_REDIS` 时跳过） |
| `./scripts/test-lua.sh`（真实 Redis Lua 集成） | ✅ 已通过 | 3/3；临时 `redis-server` 端口 16399 |
| Maven 打包 `mvn -B -DskipTests package` | ✅ 已通过 | 生成 api / worker 可执行 jar |
| Nginx 配置模板渲染 + `nginx -t`（本地 nginx 1.24） | ✅ 已通过 | 用 envsubst 渲染默认变量后校验语法 |
| YAML / JSON / Shell 语法校验 | ✅ 已通过 | compose、CI、Prometheus、Grafana、脚本 |
| `scripts/init-env.sh` 生成 `.env` | ✅ 已通过 | 600 权限，随机密钥长度满足要求 |
| Docker 镜像构建（`Dockerfile`） | ⚠️ 未执行 | 本机无 Docker |
| `docker compose up` 全栈启动与健康检查 | ⚠️ 未执行 | 本机无 Docker，且内存仅 1.6 GiB |
| `scripts/smoke_test.py` 端到端冒烟 | ⚠️ 未执行 | 依赖完整栈（MySQL/Kafka/API/Worker） |
| `scripts/backup.sh` / `restore.sh` | ⚠️ 未执行 | 依赖 Docker；Redis AOF 快照恢复逻辑已用本地 redis-server 单独验证 |
| Prometheus 告警规则求值与 Grafana 面板加载 | ⚠️ 未执行 | 仅做 YAML/JSON 语法与指标名静态核对 |
| k6 压测（`loadtest/seckill.js`） | ⚠️ 未执行 | 本机无 k6/Docker；脚本未在真实 k6 运行时验证 |
| 真实 50k+ QPS 性能 | ⚠️ 未验证 | 需在目标规格机器上压测调优 |

首次在 Docker 主机部署时，建议按 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) 的「首次部署验证」逐步执行 `docker compose up -d --build` → 健康检查 → `python3 scripts/smoke_test.py` → `./scripts/loadtest.sh`，如遇环境相关问题按 RUNBOOK 排查。
