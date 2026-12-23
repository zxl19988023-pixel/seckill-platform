# 核心图示

本文档汇总三张最关键的图，帮助快速理解系统边界、业务全链路和异常补偿语义。更详细的文字说明见 [ARCHITECTURE.md](ARCHITECTURE.md)。

| 图 | 回答的问题 | 主要读者 |
|---|---|---|
| [1. 系统架构与部署拓扑图](#1-系统架构与部署拓扑图) | 有哪些组件、谁调用谁、哪些是同步强依赖、数据放在哪里 | 开发 / 运维 / 新人 |
| [2. 秒杀全链路业务泳道图](#2-秒杀全链路业务泳道图) | 一次秒杀从取 path 到支付经过哪些角色，为什么返回 `QUEUING`、订单是异步落的、失败分支在哪 | 产品 / 测试 / 开发 |
| [3. 取消 / 超时 / 异常补偿时序图](#3-取消--超时--异常补偿时序图) | 取消、超时、对账、DLT 如何回补库存；哪些操作幂等；失败后谁来兜底 | 开发 / 值班运维 |

---

## 1. 系统架构与部署拓扑图

用途：展示单台 VM 上 Docker Compose 的组件拓扑，以及**同步热路径（API → Redis Lua）**与**异步落单链路（Redis Stream → Relay → Kafka → Consumer → MySQL）**的边界。API 只依赖 Redis 处理秒杀预占，不直接连接 Kafka；Worker 负责中继、消费与补偿任务。

```mermaid
flowchart LR
    Client["客户端<br/>浏览器 / App / k6 压测"]

    subgraph VM["单台 Linux VM · Docker Compose（project: seckill）"]
        direction LR
        NG["nginx:1.27-alpine<br/>唯一公网入口 HTTP_PORT→80<br/>IP 限流 / keepalive / 屏蔽 /actuator"]

        subgraph APP["应用层（无状态，可水平扩展）"]
            direction TB
            API["seckill-api :8080（仅内部）<br/>JWT 认证 · 本地限流 · 熔断<br/>path / execute / result / order / admin"]
            WK["seckill-worker :8081（仅内部）<br/>Relay · 主消费者 · DLT 消费者<br/>超时关单 · 对账补偿 · 库存指标"]
        end

        subgraph INFRA["数据与消息层"]
            direction TB
            R[("Redis 7 :6379<br/>stock / sold / meta / path / limit / released<br/>Stream outbox · AOF everysec")]
            K[("Kafka 3.8 KRaft :9092<br/>seckill.order.create.v1（12 分区）<br/>seckill.order.create.v1.DLT")]
            DB[("MySQL 8 :3306<br/>t_user / t_goods<br/>t_seckill_activity / t_seckill_order")]
        end

        subgraph OBS["observability profile（可选，默认绑 127.0.0.1）"]
            direction TB
            PROM["Prometheus :9090"]
            GRAF["Grafana :3000"]
        end
    end

    Client -->|"HTTP/HTTPS JSON"| NG
    NG -->|"API_UPSTREAM keepalive"| API

    API -->|"同步热路径：一次 Lua 原子完成<br/>校验 path → 限流 → 窗口 → 去重 → 扣库存 → XADD"| R
    API -->|"JDBC：登录、活动/订单查询、支付/取消"| DB

    WK -->|"Relay：XREADGROUP 读 Stream<br/>Kafka 确认后 XACK + XDEL"| R
    WK -.->|"Redisson 任务锁"| R
    WK -->|"KafkaTemplate.send（acks=all）"| K
    K -->|"@KafkaListener 手动 ack"| WK
    WK -->|"MyBatis：订单落库 / 对账 / 补偿"| DB

    PROM -.->|"scrape /actuator/prometheus"| API
    PROM -.->|"scrape /actuator/prometheus"| WK
    GRAF -->|"PromQL"| PROM

    classDef edge fill:#fff7e6,stroke:#d48806,color:#000
    classDef app fill:#e6f4ff,stroke:#1677ff,color:#000
    classDef data fill:#f6ffed,stroke:#389e0d,color:#000
    class NG edge
    class API,WK app
    class R,K,DB data
```

读图要点：

- **同步路径只有一条**：客户端 → Nginx → `seckill-api` → Redis（单次 Lua）。热路径不访问 MySQL/Kafka，因此吞吐由 API 实例数与 Redis 决定。
- **Redis 是预占的权威状态**：库存、`sold`、活动窗口、一次性 path、回滚幂等集合、Stream outbox 都在 Redis；AOF 保证重启可恢复。
- **异步落单**：Lua 内 `XADD` 与扣库存原子生效，worker 的 Relay 再把事件转发到 Kafka；Kafka 确认后才会 `XACK + XDEL`。Kafka 消费失败重试后进入 DLT，由 DLT 消费者回滚并移出 `sold`。
- **只有 Nginx 对宿主机暴露端口**；API/Worker 的 Actuator 与 Prometheus 指标只在内部网络被抓取，`/actuator/**` 经 Nginx 一律 404。
- **持久化卷**：`seckill_redis_data`（AOF）、MySQL 数据卷、Kafka 日志卷由 compose 管理；`observability` 与 `loadtest` 为可选 profile。

---

## 2. 秒杀全链路业务泳道图

用途：把用户、接入层（Nginx + API）、Redis、Worker、Kafka、MySQL 放到同一张泳道图中，按时间顺序展示「取 path → execute 原子预占 → `200 QUEUING` → Relay/Kafka 异步落单 → 轮询结果 → 支付/取消」，并标出每个失败分支的返回位置。

![秒杀全链路业务泳道图](diagrams/seckill-flow-swimlane.svg)

> 图源：[diagrams/seckill-flow-swimlane.puml](diagrams/seckill-flow-swimlane.puml)（PlantUML 泳道活动图，静态 SVG 由 PlantUML/Kroki 生成；修改后重新渲染覆盖 SVG 即可）。点击图片可查看原尺寸。

读图要点：

1. **path 一次性**：`GET /seckill/path/{activityId}` 生成的 token 绑定 `activityId + userId`，TTL 30s；`execute` 只要通过 path 校验就立即 `DEL`，即使后续因限流/重复/售罄被拒绝，同一 path 再次使用也会返回 `403 / 4003`。
2. **热路径一个 Lua 完成六件事**：校验并消费 path → `INCR` 用户限流（5 次/秒）→ 用 Redis `TIME` 校验活动窗口 → `SISMEMBER sold` 去重 → `DECR stock + SADD sold` → `XADD seckill:stream:orders`。返回 `1` 表示预占成功，API 返回 `200 + state=QUEUING`。
3. **`QUEUING` 不是订单已创建**：只表示库存已预占、事件已进入 outbox。订单由 Worker 异步落库，前端轮询 `GET /seckill/result/{activityId}`，结果可能是 `ORDER_CREATED` / `QUEUING` / `NOT_RESERVED`。
4. **业务拒绝映射**：`-2` 非法 path → `403/4003`；`-3` 限流 → `429/4008`；`-6` 未就绪 → `409/4022`；`-4` 未开始 → `409/4004`；`-5` 已结束 → `409/4005`；`-1` 重复购买 → `409/4007`；`0` 售罄 → `409/4006`。
5. **Relay 至少一次**：Kafka 发送失败或 worker 崩溃时条目留在 Stream PEL，2s 退避重试；空闲超过 60s 的条目由认领者通过 `XCLAIM` 接管。下游消费以 DB 唯一键 `(user_id, activity_id)` 与 `sold` 校验保证幂等。
6. **取消/超时后不可复购**：回滚 Lua 使用 `token=order:{orderId}` 且 `removeFromSold=false`，只回补库存、保留 `sold` 成员；只有 DLT 死事件回滚使用 `token=event:{eventId}` 且移出 `sold`，用户才能重新购买。
7. **支付与取消/超时的竞争**：都用条件 SQL（`WHERE status=0`）更新，只有一个能成功，另一个返回 `409/4032` 或按已读状态幂等返回。

---

## 3. 取消 / 超时 / 异常补偿时序图

用途：这是本系统最需要说清楚的可靠性部分。图中分四个场景：

- **A. 用户取消未支付订单**：DB 条件更新成功 → 幂等回滚 Redis 库存；回滚失败不向用户报错，交给对账补偿。
- **B. 超时关单**：worker 定时任务加 Redisson 锁扫描 `UNPAID` 超时订单，条件更新后使用同一 `order:{orderId}` token 回滚。
- **C. 对账补偿 + 一致性审计**：每 60s 重试近 24h 已取消订单的未回补库存，并审计运行态不变量；**只告警，不自动覆盖库存**。
- **D. 事件无法落单 → DLT → 回滚预占**：主消费者重试 3 次仍失败（或毒丸）后进入 DLT，DLT 消费者无限重试补偿，成功时移出 `sold` 允许用户重试购买。

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant API as seckill-api
    participant DB as MySQL
    participant R as Redis 7
    participant M as 主消费者<br/>OrderCreateConsumer
    participant K as Kafka
    participant D as DLT 消费者<br/>OrderDltConsumer
    participant T as Worker 定时任务<br/>Timeout / Reconcile

    Note over U,R: 约定：取消/超时回滚 token=order:{orderId} 且保留 sold（不可复购）；<br/>DLT 回滚 token=event:{eventId} 并移出 sold（允许重新购买）

    rect rgb(230, 244, 255)
    Note over U,R: 场景 A：用户取消未支付订单
    U->>API: POST /order/cancel/{orderId}
    API->>DB: SELECT t_seckill_order WHERE id=?
    alt 订单已 PAID
        API-->>U: 409 / 4032 订单状态不允许该操作
    else 订单已 CANCELED
        API->>R: EVAL seckill_rollback.lua<br/>token=order:{orderId}, removeFromSold=false
        R-->>API: 1 回补 / 0 幂等已处理 / -1 运行态缺失
        API-->>U: 200 订单（幂等返回）
    else 订单 UNPAID
        API->>DB: UPDATE ... SET status=2 WHERE id=? AND user_id=? AND status=0
        DB-->>API: affected=1 或 0（被支付/超时抢先）
        alt affected=1：取消成功
            API->>R: EVAL seckill_rollback.lua<br/>KEY stock/sold/empty/released/meta<br/>token=order:{orderId}, removeFromSold=false
            R-->>API: 1 已释放 / 0 幂等已处理 / -1 运行态缺失
            Note over API,R: Redis 异常或 -1：只记日志与 seckill_orders_rollback_failed_total<br/>不向用户报错（MySQL 状态为准），交由场景 C 补偿
            API-->>U: 200 订单 CANCELED（即使回滚暂时失败）
        else affected=0：发生并发
            API->>DB: 重新查询订单最新状态
            alt 最新为 CANCELED
                API->>R: EVAL rollback Lua（token=order:{orderId}）
                API-->>U: 200 订单（幂等）
            else 最新为 PAID
                API-->>U: 409 / 4032 订单状态不允许该操作
            end
        end
    end
    end

    rect rgb(246, 255, 237)
    Note over T,R: 场景 B：超时关单（每 30s，worker）
    T->>R: Redisson tryLock seckill:lock:order-timeout（租期 60s）
    T->>DB: SELECT ... WHERE status=0 AND create_time < now-30min LIMIT batch
    DB-->>T: 超时未支付订单列表
    loop 每个超时订单
        T->>DB: UPDATE ... SET status=2 WHERE id=? AND status=0
        DB-->>T: affected=1 才继续（否则跳过）
        T->>R: EVAL seckill_rollback.lua<br/>token=order:{orderId}, removeFromSold=false
        R-->>T: 1 / 0 / -1（失败留给场景 C）
    end
    T->>R: Redisson unlock
    end

    rect rgb(255, 247, 230)
    Note over T,R: 场景 C：对账补偿 + 一致性审计（每 60s，worker）
    T->>R: Redisson tryLock seckill:lock:reconcile（租期 120s）
    T->>DB: SELECT CANCELED 订单 WHERE update_time >= now-24h LIMIT 500
    DB-->>T: 最近取消的订单
    loop 每个已取消订单
        T->>R: EVAL seckill_rollback.lua<br/>token=order:{orderId}, removeFromSold=false
        R-->>T: 1 此次补回 / 0 之前已回补 / -1 运行态已过期
    end
    T->>DB: 对每个 PREHEATED 活动：统计 active(UNPAID+PAID) 与 CANCELED 订单数
    T->>R: GET stock / SCARD sold / XLEN stream / XINFO GROUPS
    R-->>T: 运行态与 Stream/PEL 状态
    T->>T: 校验 remaining + active == initial（结束后且 Stream 排空）<br/>以及 sold >= active + canceled；违背 → ERROR 日志 + 更新 seckill_consistency_mismatches
    T->>R: Redisson unlock
    end

    rect rgb(249, 240, 255)
    Note over M,D: 场景 D：事件无法落单 → DLT → 回滚预占（允许用户重买）
    M->>DB: createOrder：INSERT t_seckill_order (UNPAID)
    DB-->>M: 抛出异常（MySQL 不可用 / 活动缺失等）
    Note over M,K: Kafka 容器 FixedBackOff(1s, 3 次) 重试；<br/>仍失败 DeadLetterPublishingRecoverer → 同分区 DLT 并提交原 offset
    M->>K: 原事件 → seckill.order.create.v1.DLT
    K->>D: 消费 DLT（手动 ack，FixedBackOff 2s 无限重试）
    D->>DB: SELECT order WHERE user_id=? AND activity_id=?
    alt 订单已存在（落库成功但 ack 失败）
        D->>K: acknowledge（skipped_order_exists，不回滚）
    else 无订单
        D->>R: EVAL seckill_rollback.lua<br/>token=event:{eventId}, removeFromSold=true
        R-->>D: 1 回补并 SREM sold / 0 幂等 / -1 运行态缺失
        alt 补偿抛异常（Redis/DB 暂不可用）
            Note over D: 不 ack；DLT 容器 2s 后无限重试
        else 返回结果
            D->>K: acknowledge
            Note over D: -1 或活动缺失 → 记 failed_* 指标并告警；unparseable → 记日志后 ack
        end
    end
    end
```

读图要点：

- **幂等 token**：`seckill:released:{activityId}` 集合记录已处理的 `order:{orderId}` / `event:{eventId}`；同一 token 重复调用回滚 Lua 返回 `0`，不会重复 `INCR stock`。
- **运行态缺失返回 `-1`**：`meta` 已被过期清理或 Redis 被误清空时不盲目回补，避免把库存加回到已失效的运行态。取消/超时路径记录 `rollback_failed` 指标并等待人工核对；DLT 路径记录 `failed_runtime_missing`。
- **对账任务只审计不自动改库存**：部分失败场景下自动“修正”库存可能把可见的不一致变成真实超卖；因此它只重试幂等的取消回滚，并把不一致通过 `seckill_consistency_mismatches` 暴露给告警，由 [RUNBOOK.md](RUNBOOK.md) 的处置流程人工判断。
- **DLT 容器无限重试**：异常（Redis/DB 暂时不可用）会抛出，容器按 2s 固定退避无限重试，直到补偿成功或订单已存在；进程崩溃后未提交的 offset 会重新投递，幂等 token 吸收重复。
- **为什么取消/超时不 `SREM sold`**：防止用户在活动期间反复“占库存 → 取消 → 再占库存”；DB 唯一键也只允许同一用户同一活动一个订单。DLT 死事件没有订单，因此回滚时移出 `sold` 让用户可重新秒杀。

---

## 维护说明

- 图 1、图 3 为 Mermaid，GitHub 直接渲染；修改时保持节点/参与者命名与代码一致（`seckill_execute.lua`、`seckill_rollback.lua`、`OrderEventRelay`、`OrderCreateConsumer`、`OrderDltConsumer`、`OrderTimeoutTask`、`OrderReconcileTask`）。
- 图 2 的源文件是 `docs/diagrams/seckill-flow-swimlane.puml`，已内嵌渲染结果 `seckill-flow-swimlane.svg`（无需构建时联网）。修改流程后，用 Kroki 或本地 PlantUML 重新生成 SVG 并一起提交。
- 若后续新增接口/状态/补偿策略，优先更新这三张图和 [ARCHITECTURE.md](ARCHITECTURE.md)，避免文档与实现漂移。
