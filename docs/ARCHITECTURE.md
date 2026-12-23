# 架构设计

## 1. 目标与边界

**目标**：在单机 Docker Compose 上可上线运行、可压测、可迭代的生产级秒杀系统；保证高并发下**不超卖、不重复下单、预占成功后不丢单**，并在进程崩溃或依赖短暂故障后可自愈。

**非目标**：真实支付、履约发货、风控/验证码、多租户、跨机房容灾。这些在 [README](../README.md) 的「已知限制与后续迭代」中列明。

> 核心图示：[系统架构与部署拓扑](diagrams.md#1-系统架构与部署拓扑图)、[秒杀全链路业务泳道图](diagrams.md#2-秒杀全链路业务泳道图)、[取消/超时/异常补偿时序图](diagrams.md#3-取消--超时--异常补偿时序图)。

**核心取舍**：热点路径只访问 Redis（单次 Lua，无数据库、无跨服务调用）；数据库只保存权威订单与配置；Redis 与 Kafka 之间用 Redis Stream 作为事务性 outbox 解耦。这样做的代价是 Redis 成为强依赖（熔断快速失败 + 恢复后继续），换来的是极低的单请求延迟和明确的失败语义。

---

## 2. 模块与组件

| 模块 | 类型 | 职责 |
|---|---|---|
| `seckill-common` | jar | `Result` 信封、`ErrorCode`、`SeckillException`、`SeckillOrderEvent`、Redis key 构造、常量 |
| `seckill-core` | jar | 实体/Mapper、Flyway 迁移、Lua 脚本、Redis/Kafka 配置、`SeckillProperties`、核心服务（活动/商品/订单/预占）、指标 |
| `seckill-api` | Spring Boot 应用（:8080） | REST 接口、JWT 无状态认证、Spring Security 授权、本地令牌桶 + 熔断、异常处理、TraceId 过滤器；**不连接 Kafka** |
| `seckill-worker` | Spring Boot 应用（:8081，仅内部） | Stream→Kafka Relay、订单消费（主 + DLT）、超时关单、对账补偿、库存指标任务、Redisson 任务锁 |

其余基础设施：

- **Nginx**：唯一公网入口，IP 级 `limit_req`/`limit_conn`、keepalive upstream、`X-Request-Id` 透传、屏蔽 `/actuator/`、`/healthz`。
- **MySQL 8**：`t_user`、`t_goods`、`t_seckill_activity`、`t_seckill_order`。Flyway 在 API 和 Worker 启动时均会校验/迁移（`validate-on-migrate=true`），两个容器并发启动由 Flyway 锁保护。
- **Redis 7**：`noeviction`、AOF `everysec`。保存库存、已售集合、活动元信息、一次性 path、用户限流计数、回滚幂等集合、Stream outbox、活动读缓存。
- **Kafka 3.8 KRaft 单 broker**：`seckill.order.create.v1` 与 `.DLT` 两个主题，默认 12 分区。
- **Prometheus / Grafana**（可选 profile）：抓取两个应用的 `/actuator/prometheus`。

---

## 3. 状态机

### 3.1 活动 `t_seckill_activity.status`

```
DRAFT(0) --[preheat: UPDATE ... WHERE status=0]--> PREHEATED(1) --[endActivity / end_time 到达]--> ENDED(2)
```

- 创建后为 `DRAFT`，不可秒杀。
- `preheat` 通过条件 SQL `UPDATE t_seckill_activity SET status=1 WHERE id=? AND status=0` 竞争，只有一个实例/请求成功，随后执行 `seckill_preheat.lua` 初始化 Redis。
- 预热 Lua 若发现 `meta` 已存在且 `sold` 集合非空，返回 `0` 拒绝重置；服务层将其视为「已有活跃预占，保留 `PREHEATED` 并复用现有运行态」，防止「预热响应丢失 → 重试 → 已有买家 → 重置库存」导致超卖。若初始化抛异常则把 DB 回退为 `DRAFT` 并返回 `503 / 5000`，可重试。
- 若 DB 已是 `PREHEATED` 但 Redis 运行态缺失（如 Redis 被误清空），`preheat` 返回 `503` 要求人工核对，不会静默重建（避免覆盖已售订单对应库存）。
- 到期不必定时改 DB：热路径 Lua 用 Redis `TIME` 对比 `meta.endAt`，到期后返回 `-5`（已结束）；读接口按时间计算 `phase=ENDED`。
- `endActivity` 先更新 Redis `meta.endAt=0`（立即生效于所有 API 副本），再幂等更新 DB 状态为 `ENDED`。两步均幂等，第二步失败返回 `503` 可重试。

### 3.2 订单 `t_seckill_order.status`

```
(事件消费) --> UNPAID(0) --[pay]--> PAID(1)
                   |
                   +--[cancel by user / timeout task]--> CANCELED(2)
```

全部迁移用条件 SQL（`WHERE status = 0 AND user_id = ?` 等）保证并发下只有一个成功：支付与取消/超时竞争时，谁先完成条件更新谁生效，另一方得到 `409 / 4032`。

---

## 4. 热路径：`seckill_execute.lua`

调用方：`SeckillReservationService.execute` → `SeckillAppService.execute`（先本地限流、再熔断器）。

**KEYS**：`[path, stock, sold, empty, limit, stream, meta]`
**ARGV**：`[userId, pathToken, userLimit, userWindowMs, eventJson]`

执行顺序与返回值：

| 步骤 | 条件 | 返回 | API 映射 |
|---|---|---|---|
| 1 | `GET path != ARGV[2]`（不存在/不匹配/已被使用） | `-2` | `403 / 4003 INVALID_PATH` |
| 2 | 校验通过后立即 `DEL path`（一次性，后续步骤失败也消耗） | — | — |
| 3 | `INCR limit`，首次或 TTL 丢失时 `PEXPIRE windowMs`；超过 `userLimit` | `-3` | `429 / 4008 RATE_LIMITED` |
| 4 | `meta` 不存在或无 `startAt/endAt` | `-6` | `409 / 4022 ACTIVITY_NOT_READY` |
| 5 | Redis `TIME < startAt` | `-4` | `409 / 4004 ACTIVITY_NOT_STARTED` |
| 6 | Redis `TIME >= endAt` | `-5` | `409 / 4005 ACTIVITY_ENDED` |
| 7 | `SISMEMBER sold userId` | `-1` | `409 / 4007 DUPLICATE_PURCHASE` |
| 8 | `EXISTS empty` 或 `stock <= 0`（后者写入 `empty` 并设过期） | `0` | `409 / 4006 SOLD_OUT` |
| 9 | `DECR stock`、`SADD sold userId`（设置 `expireAt` 过期）、`XADD stream * event <json>` | `1` | `200 {eventId, state:"QUEUING"}` |

设计要点：

- 所有时间判断用 Redis 服务端 `TIME`，避免多 API 实例时钟漂移影响窗口。
- 限流计数在窗口/重复检查之前递增：恶意用户无法通过反复探测绕过限流；代价是被限流的请求也会消耗一次 path。
- `empty` 是售罄快速标记，回滚释放库存时删除，避免已售罄活动继续执行 `SISMEMBER`/`GET` 等命令。
- 事件 JSON 包含 `eventId`（UUID）、`activityId`、`userId`、`createdAt`，在 Lua 内入队与扣库存原子生效。

其余 Lua：

- `seckill_preheat.lua`：`sold` 非空且 `meta` 存在时拒绝（返回 0）；否则写 `stock`、`meta{startAt,endAt,expireAt}`、清理 `sold`/`empty`，并给 `stock`/`meta` 设置 `PEXPIREAT expireAt`。
- `seckill_rollback.lua`：`meta` 不存在返回 `-1`（运行态已过期/被清空，不盲目回补）；`SADD released token` 返回 0 表示已处理（幂等，返回 `0`）；否则 `INCR stock`、按参数决定是否 `SREM sold userId`、`DEL empty`，返回 `1`。
- `seckill_end.lua`：`meta` 存在则 `HSET meta endAt 0`（立即结束），返回 1；不存在返回 0。

---

## 5. Redis 数据结构

key 前缀均为 `seckill:`。

| Key | 类型 | TTL | 说明 |
|---|---|---|---|
| `stock:{activityId}` | string(int) | `expireAt` | 剩余可售库存 |
| `sold:{activityId}` | set(userId) | `expireAt` | 成功预占过的用户（取消/超时后仍保留，禁止复购） |
| `empty:{activityId}` | string `"1"` | `expireAt` | 售罄快速标记；回滚时删除 |
| `meta:{activityId}` | hash | `expireAt` | `startAt`、`endAt`、`expireAt`（epoch ms） |
| `path:{activityId}:{userId}` | string | `SECKILL_PATH_TTL_SECONDS`(30s) | 一次性动态 path token |
| `limit:{activityId}:{userId}` | string(int) | `userWindowMs`(1000ms) | 用户级固定窗口计数 |
| `released:{activityId}` | set(token) | `expireAt` | 回滚幂等标记：`order:{orderId}` / `event:{eventId}` |
| `seckill:stream:orders` | stream | 无（条目处理后被 `XDEL`） | 订单事件 outbox |
| `seckill:lock:order-timeout` | Redisson 锁 | 任务级 | 超时关单任务互斥 |
| `seckill:lock:reconcile` | Redisson 锁 | 任务级 | 对账补偿任务互斥 |

`expireAt = endAt + SECKILL_RESERVATION_GRACE_DAYS`（默认 7 天）。活动结束后的宽限期内，取消/超时回补、DLT 回滚、对账任务仍能操作运行态；宽限期后 key 自动过期，不再回补（此时活动早已结束，对账任务只审计 `status=PREHEATED` 且 `endTime` 未过的活动）。

> 读缓存：`ActivityService` 只用进程内 Caffeine（`SECKILL_ACTIVITY_CACHE_TTL_SECONDS`，默认 2s）缓存活动列表与详情；创建/预热/结束会主动失效本实例缓存（其他实例最多延迟一个 TTL）。`RedisKeys` 中预留的 `seckill:activity:*` 常量当前未使用。

---

## 6. Outbox：Redis Stream → Kafka → 订单

### 6.1 Relay（`OrderEventRelay`，worker）

- 启动时幂等创建 consumer group（`seckill:stream:orders` / `seckill-order-relay`），`XGROUP CREATE ... MKSTREAM 0`。
- 调度：`fixedDelay = SECKILL_RELAY_POLL_MS`(50ms)，单次最多 `SECKILL_RELAY_MAX_BATCHES`(20) 批，每批 `SECKILL_RELAY_BATCH_SIZE`(200) 条。
- 消费名默认取容器 `HOSTNAME`（compose 中每个 worker 副本不同），便于多副本各自消费与 pending 归属。
- 流程：先读 PEL 中归属自己的 pending 条目（`XREADGROUP ... 0`），再读新消息（`>`）；解析 JSON；按 `key = activityId:userId` 调 `KafkaTemplate.send`（幂等生产者 `acks=all`）。等待所有 future 完成（超时 `SECKILL_RELAY_KAFKA_TIMEOUT_MS`=5s）后，**仅对 Kafka 确认成功的条目**执行 `XACK` + `XDEL`。
- 发送失败：保留在 PEL，设置退避 `retry-backoff-ms`（2s）后重试；`XACK`/`XDEL` 失败导致的重复投递由消费端幂等吸收。
- 毒丸条目（缺少 `event` 字段/JSON 无法解析）：直接转投 DLT 主题并 `XACK`+`XDEL`（原样负载，缺失时写占位），计入 `seckill_relay_events_total{outcome="poison_sent_to_dlt"}`。
- 认领者：`claim-interval-ms`(30s) 用独立 consumer `relay-claimer` 执行 `XCLAIM`（`streamOps.claim`，最小空闲 `claim-min-idle-ms`=60s），把其他 consumer 长时间未确认的 pending 条目转给自己并转发；claim 失败留在 `relay-claimer` 的 PEL，由每个认领周期开始时先处理自身 pending 再继续认领。
- 每轮更新 `seckill_relay_stream_length` 与 `seckill_relay_stream_pending`。

### 6.2 Kafka 主题

- `seckill.order.create.v1`（默认 12 分区，单机副本 1）：订单创建事件；`auto.create.topics.enable=false`，由 `KafkaTopicConfig`（`NewTopic` bean + `KafkaAdmin`）创建。
- `seckill.order.create.v1.DLT`：主消费者重试耗尽或毒丸事件；分区数与主主题一致。

### 6.3 主消费者（`OrderCreateConsumer`）

- 手动 ack（`AckMode.MANUAL`），`concurrency = SECKILL_KAFKA_CONSUMER_CONCURRENCY`(3)，`max-poll-records=200`，`auto-offset-reset=earliest`。
- `orderService.createOrder(event)` 逻辑：
  1. `SISMEMBER sold userId` 为假 → 跳过（`SKIPPED_NOT_RESERVED`，例如已被 DLT 回滚的重复事件）；
  2. 已存在 `(userId, activityId)` 订单 → 跳过（`DUPLICATE`）；
  3. 查询活动（不存在抛 `IllegalStateException` → 重试 → DLT）；
  4. 插入订单，金额取活动当前秒杀价，状态 `UNPAID`；唯一键冲突被捕获视为 `DUPLICATE`。
- 异常处理：可重试异常按 `FixedBackOff(1000ms, 3)` 重试 3 次，仍失败由 `DeadLetterPublishingRecoverer` 发布到同分区 DLT，并提交原 offset（`commitRecovered=true`）；`IllegalArgumentException`（反序列化失败）不重试直接进 DLT。业务成功后才 `acknowledge()`。

### 6.4 DLT 消费者（`OrderDltConsumer`）

- 手动 ack，`FixedBackOff(SECKILL_KAFKA_DLT_RETRY_MS=2000, UNLIMITED)`：补偿成功前无限重试（如 Redis 短暂不可用）。
- `orderService.releaseReservationForDeadEvent(event)`：
  - 无法解析 → 记录 `dlt_processed{outcome="unparseable"}` 后 ack（只能丢弃，监控告警）；
  - DB 已存在该用户订单 → 不回滚（`skipped_order_exists`）；
  - 活动不存在 → `failed_activity_missing`；
  - 否则调用回滚 Lua：token=`event:{eventId}`，`removeFromSold=true`（允许用户重新购买），返回 `-1` 则 `failed_runtime_missing`；异常抛出由容器无限重试。

---

## 7. 取消、超时与补偿

| 触发 | DB 迁移 | Redis 回滚 token | 是否移出 `sold` | 失败兜底 |
|---|---|---|---|---|
| 用户取消 `POST /order/cancel/{id}` | `UNPAID→CANCELED` 条件更新 | `order:{orderId}` | 否（禁止复购） | `OrderReconcileTask` 每分钟重试最近 24h 已取消订单的回补 |
| 超时未支付（`OrderTimeoutTask`，每 30s） | `UNPAID→CANCELED`（`create_time < now - 30min`） | `order:{orderId}` | 否 | 同上 |
| DLT 死事件（`OrderDltConsumer`） | 无订单 | `event:{eventId}` | 是（可重试购买） | DLT 容器无限重试（2s 间隔） |

- 用户取消与超时关单竞争：条件 SQL 只有一个成功；`releaseCanceledOrder` 在 DB 提交后调用，失败只记录日志与指标（`seckill_orders_rollback_failed_total{trigger="cancel"}` 实际在服务层统一计数），不向用户报错；对账任务补偿同一 token，Lua 幂等。
- `OrderTimeoutTask` 使用 Redisson 锁 `seckill:lock:order-timeout`（`tryLock` 带租期，try/finally 释放），防止多 worker 副本重复扫描；即便重复，条件更新也安全。
- `OrderReconcileTask`（每 60s，Redisson 锁）：
  1. 拉取最近 `reconcile-lookback-hours`(24h) 的已取消订单（每批 500），逐个 `compensateCanceledOrder`（幂等释放）；
  2. 审计所有 `status=PREHEATED` 且 `endTime > now` 的活动：`剩余库存 + 有效订单数（UNPAID+PAID）== stock_count`？不一致计数并告警 `seckill_consistency_mismatches`，同时更新 `seckill_stock_remaining`。
- `StockMetricsTask`（每 10s）刷新已预热活动的剩余库存指标。

> 四类补偿流程（用户取消 / 超时关单 / 对账补偿 / DLT 死事件）的时序图见 [diagrams.md](diagrams.md#3-取消--超时--异常补偿时序图)。

**不变量**：对处于运行态的活动，`Redis 剩余库存 + 有效订单数(UNPAID+PAID) == 初始库存`；`sold` 集合是「成功预占过的用户」的超集（包含已取消/超时的用户，不包含 DLT 回滚的用户）。`sold` 大小在正常流程下 ≥ 有效订单数。

---

## 8. 失败模式分析

| 故障 | 影响 | 系统行为 | 恢复 |
|---|---|---|---|
| Redis 不可用/超时 | 秒杀、path、读活动、回滚失败 | API 本地熔断打开，快速返回 `503 / 5000`（不拖垮 Tomcat 线程）；取消订单 DB 仍成功、回滚失败留给对账；Relay 读 Stream 失败重试；DLT 无限重试 | Redis 恢复（AOF 恢复数据）后熔断半开自动探测恢复；对账任务补做取消回滚 |
| API 进程崩溃 | 该实例请求失败 | 无状态，无本地会话；Nginx 自动重试/摘除（`max_fails`）；最多丢失正在处理请求的响应，path 已消费用户可重新获取 | 重启/多副本 |
| Worker 崩溃（Stream 已收未转） | 订单延迟 | 事件留在 PEL；其他副本/重启后的认领者在 60s 后 `XCLAIM` 并转发；Stream 持续由 AOF 保存 | 重启/多副本 |
| Kafka 不可用 | 订单延迟，Stream 积压 | Relay 不 ACK，退避重试；库存仍可正常预占；积压告警 | Kafka 恢复后 Relay 自动追平 |
| 消费到落库之间崩溃 | 重复消费 | offset 未提交，`earliest` 重新投递；`createOrder` 幂等（已存在订单 → DUPLICATE） | 自动 |
| 落库成功但 ack 失败/崩溃 | 重复消费 | 同上，幂等跳过 | 自动 |
| 事件坏数据/持续失败 | 单条订单无法创建 | 重试 3 次 → DLT → DLT 消费者幂等回补库存并移出 `sold`（可重试） | 告警后人工排查 DLT 主题 |
| MySQL 不可用 | 新订单无法落库、活动/订单读失败 | 热路径秒杀仍可预占（Redis 独立），事件在 Kafka/Stream 积压；消费重试→DLT；DLT 无限重试等待 MySQL；恢复后订单追平 | MySQL 恢复；注意 DLT 重试期间若主消费者已把大量事件转入 DLT，恢复后 DLT 消费者会逐条补偿（用户可重试购买），会产生部分订单缺失——需要在 RUNBOOK 中按故障时长评估是否暂停消费 |
| Redis 部分数据丢失（如 AOF 回退） | 可能出现已落库订单但 `sold` 缺失或库存回升 | `reconcile` 审计不一致告警；`createOrder` 二次去重依赖 DB 唯一键 | 人工介入对账（RUNBOOK） |
| 取消/超时回滚 Redis 失败 | 库存暂时少卖 | 对账任务重试，指标告警 | 自动 |
| 活动结束时刻到达 | — | 热路径 Lua 以 Redis `TIME` 拒绝新预占；未支付订单仍可支付/取消；回补发生在宽限期内 | 自动 |

---

## 9. 安全设计

- **认证**：HS256 JWT（签发时显式固定 `HS256`，密钥至少 32 字节且启动时校验）；claims 含 `sub`(userId)、`username`、`role`、`iss`、`iat`、`exp`；`JwtAuthenticationFilter` 无状态解析，不查库；过期/签名错误/issuer 不匹配视为匿名，受保护接口返回 `401 / 4010`。
- **授权**：`/admin/**` 需 `ROLE_ADMIN`，否则 `403 / 4011`；订单只允许本人（或 ADMIN 查询）；秒杀 path 与 userId 绑定，无法转让。
- **动态 path**：用户登录后才能获取，随机 32 字节 URL-safe token，30s TTL、一次性、Lua 内绑定校验，显著提高脚本/重放攻击成本（不是验证码替代品）。
- **限流**：Nginx IP 级 → API 本地令牌桶（每实例 5000/s）→ 用户+活动级 Lua 限流（5/s）。
- **管理面**：Nginx 不屏蔽 `/admin`（API 需 JWT），但管理员密码由环境变量提供且仅在启动时幂等创建；生产建议在 LB/WAF 额外限制 `/admin` 来源 IP。
- **Actuator**：Nginx 显式对 `/actuator/` 返回 404；compose 中 api/worker 端口不映射到宿主机，Prometheus 在内部网络抓取。
- **密钥**：`.env` 权限 600、不入库；`scripts/init-env.sh` 用 `secrets` 模块生成随机值。日志不打印密码/token。
- **输入校验**：Bean Validation（用户名正则、密码长度 8-72、金额/库存/时间窗口约束），MyBatis-Plus 参数化 SQL。
- **CORS**：默认关闭跨域（同源）；`CORS_ALLOWED_ORIGINS` 显式白名单。

---

## 10. 扩展性

- **API 无状态**：可水平扩展；compose 中 `API_UPSTREAM` 可为多副本（Swarm/DNS 轮询）或改为 Nginx `upstream` 多 `server`。本地缓存/本地限流按实例生效。
- **Worker 可水平扩展**：Relay 消费者名取 `HOSTNAME`，pending 由认领者接管；Kafka 消费并发合计建议 ≤ 分区数（12）；定时任务用 Redisson 锁互斥（单 Redis 主节点）。
- **热点 key**：单个活动的 `stock/sold/meta` 是 Redis 单线程热点；50k+ 场景下 Redis 单实例可能先成为瓶颈。迭代方向：按活动分片库存（`stock:{id}:shardN`，Lua 内轮询/随机桶并汇总）或 Redis Cluster；当前实现保持单 key 以保证强一致库存语义。
- **容量估算与调优**：见 [LOAD_TESTING.md](LOAD_TESTING.md)。
