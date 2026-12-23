# 压测与容量规划

本文档说明如何用 k6 对热路径加压、如何解读指标、以及把系统推到 50k+ QPS 需要做的调优与硬件规划。**所有数字都是规划参考，必须用目标机器实测确认。**

> 诚实声明：k6 脚本、Docker 栈和 50k 级压测**未在本仓库的开发机上执行**（无 Docker/k6，内存 1.6 GiB）。已实际验证的是真实 Redis 上的 Lua 并发正确性（120 并发抢 10 库存，恰好 10 成功、110 售罄、Stream 恰好 10 条事件、无超卖）。首次在压测机上运行时，请先小流量冒烟，再逐级加压。

---

## 1. 压测脚本做了什么

`loadtest/seckill.js`（k6）使用 `constant-arrival-rate` 场景：按固定到达率 `RATE` 发起迭代，每个迭代：

1. 取一个全局唯一合成 `userId = 1000000 + iterationInTest`，用 `JWT_SECRET` 本地签发 HS256 JWT（claim 与 API 一致：`iss/sub/username/role/iat/exp`），**不需要注册真实用户**。
2. `GET /seckill/path/{activityId}` 获取一次性 path（验证活动窗口、写 Redis path）。
3. `POST /seckill/{path}/execute` 执行 Lua 预占，记录耗时到 `seckill_execute_duration`。
   - `200/code=200`：`seckill_success_total` +1，进入第 4 步；
   - `403/409/429` 且 `code` 为业务错误（4003/4006/4007/4008 等）：`seckill_rejected_total{reason=code}` +1，属于正常拒绝；
   - `5xx` 或网络错误：计入 k6 失败并触发阈值。
4. 成功者轮询 `GET /seckill/result/{activityId}`（最多 40 次 × 0.1s = 4s 等待），拿到 `ORDER_CREATED` 后记录 `order_create_wait_ms`，并按 `PAY_RATE` 概率调用 `POST /order/pay/{orderId}`。

`setup()` 用管理员登录创建专用商品 + 活动（`STOCK` 库存，立即开始、持续 4 小时）并预热；`teardown()` 打印活动 stats 并结束活动。

**每个迭代 ≈ 2 个必需 HTTP 请求（path + execute）+ 成功者约 2–10 个请求（轮询 + 支付）**，所以总 HTTP RPS ≈ `RATE × (2 + 成功者占比 × (轮询次数 + PAY_RATE))`。

### 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `BASE_URL` | `http://api:8080` | 在 compose 内直连 API；设 `http://nginx` 走边缘（会受 Nginx IP 限流影响，所有请求来自同一容器 IP！） |
| `JWT_SECRET` / `JWT_ISSUER` | 从 `.env` 注入 | 必须与 API 配置一致 |
| `ADMIN_USERNAME` / `ADMIN_PASSWORD` | 从 `.env` 注入 | setup/teardown 使用 |
| `RATE` | `2000` | 到达率（迭代/秒） |
| `DURATION` | `30s` | 持续时长 |
| `PRE_VUS` / `MAX_VUS` | `500` / `2000` | 预分配/最大虚拟用户 |
| `STOCK` | `1000` | setup 创建的活动库存 |
| `PAY_RATE` | `0.8` | 成功者中立即支付的比例 |

脚本阈值：`http_req_failed < 1%`、`seckill_execute_duration` P95 < 300ms / P99 < 800ms、`order_create_wait_ms` P95 < 5000ms、`checks > 99%`。

> **注意**：售罄后 `STOCK` 个成功名额用完，后续迭代都会在 execute 快速返回 `409/4006`（sold_out）。压测"稳态成功吞吐"需要把 `STOCK` 设得足够大（≥ 期望成功总数 = 累计成功量，或使用超时关单/取消释放的库存，或每个场景用短 `DURATION` 反复跑）。压测售罄后的拒绝路径吞吐同样有价值（这是真实秒杀高峰的常态），但 `order_create_wait_ms` 和落单链路只在前 `STOCK` 次成功时被测到。

### 运行方式

```bash
# 1) 确保 .env 已生成，核心栈已启动
./scripts/init-env.sh      # 若尚未生成
docker compose up -d --build

# 2) 观测（推荐同时打开）
docker compose --profile observability up -d
# ssh -L 3000:127.0.0.1:3000 -L 9090:127.0.0.1:9090 <user>@<host>

# 3) 小流量试跑（直接打 API，避免 Nginx 单 IP 限流干扰测量）
RATE=200 DURATION=15s STOCK=500 ./scripts/loadtest.sh

# 4) 逐级加压（每次只改变 RATE，记录结果）
for r in 500 1000 2000 4000 8000; do
  RATE=$r DURATION=60s STOCK=200000 PAY_RATE=0.2 ./scripts/loadtest.sh | tee loadtest/results/rate-$r.txt
  sleep 20
done

# 5) 走 Nginx 边缘测试（需要把 NGINX_IP_RATE 调大或 BASE_URL 指定 nginx）
BASE_URL=http://nginx RATE=500 DURATION=30s STOCK=10000 ./scripts/loadtest.sh
```

`scripts/loadtest.sh` 等价于：

```bash
docker compose --profile loadtest run --rm --no-deps k6 run /scripts/seckill.js
```

> 当前 compose 的 `k6` 服务**没有挂载结果输出卷**；需要保存 HTML/JSON 报告时，可临时用 `docker run --rm --network seckill_default -v "$PWD/loadtest:/scripts" -v "$PWD/loadtest/results:/results" -e BASE_URL=http://api:8080 ... grafana/k6:0.52.0 run --summary-export /results/summary.json /scripts/seckill.js`（镜像/网络名按实际调整）。`loadtest/results/` 已在 `.gitignore` 中。

**压测客户端不要和被测系统抢同一台机器**：k6 自身也消耗大量 CPU/网络。理想做法是独立压测机（同可用区、低 RTT），使用多台 k6 或用 `constant-arrival-rate` 分摊到多个 k6 实例（每个实例 `RATE` 之和 = 目标）。若只能在单机上跑，对外结果要打折扣并观察 `docker stats` 中 k6 的 CPU 占用。

---

## 2. 解读结果与正确性校验

压测后必须同时检查**性能**与**正确性**：

```bash
# 活动 stats：PASS = consistent=true 且 remainingStock + activeOrders == initialStock
curl -s http://127.0.0.1/admin/activities/<id>/stats -H "Authorization: Bearer $ADMIN_TOKEN" | jq

# 订单分布（active = unpaid + paid；total = active + canceled）
docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" -e "
  SELECT activity_id, status, COUNT(*) FROM t_seckill_order GROUP BY activity_id, status ORDER BY activity_id, status;"'

# 链路是否排空
docker compose exec -T redis redis-cli XLEN seckill:stream:orders
docker compose exec -T redis redis-cli XINFO GROUPS seckill:stream:orders
docker compose exec -T kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group seckill-order-worker

# Grafana 关键面板：seckill_requests_total{result}、P99、seckill_orders_total{outcome}、relay length/pending、consistency mismatches
```

判定标准：

1. `remainingStock + activeOrders == initialStock`，`consistent=true`，`seckill_consistency_mismatches == 0`；
2. 不存在同一用户多单（DB 唯一键保证，可 SQL 校验 `SELECT user_id, activity_id, COUNT(*) c ... HAVING c > 1` 应为空）；
3. 成功预占数 == 最终创建的订单数 + 测试中取消/异常补偿数（对固定 `STOCK` 且不取消的场景，`seckill_orders_total{outcome="created"} == STOCK`，`XLEN == 0`，`pending == 0`，无 DLT 积压）；
4. k6 输出中 `http_req_failed < 1%`，业务拒绝中的 `sold_out / duplicate / rate_limited` 占比符合预期，**5xx/503 应接近 0**（压测目标是测容量，不是测过载保护）。

若出现 `seckill_consistency_mismatches > 0`、5xx 显著或订单数不符，先按 [RUNBOOK.md](RUNBOOK.md) 排查，再继续加压。

---

## 3. 50k+ QPS 的现实约束

"50k+ QPS" 需要明确口径：是**秒杀 execute 请求 QPS**，还是**含 path、结果轮询、支付的总 HTTP QPS**，以及成功比例。本系统热路径每个成功/拒绝请求都要访问 Redis（`execute` Lua 内含约 15 次 `redis.call`；`path` 接口 2–3 次），而 **Redis 单实例命令执行是单线程的**，因此容量模型大致是：

```
所需 Redis 实例吞吐（ops/s） ≈ execute_QPS × 15 + path_QPS × 3 + 写事件/回滚/Relay/定时任务开销
```

- 单 Redis 实例在普通云主机上简单命令约 8–12 万 ops/s，含 Lua 逻辑的热点路径通常能支撑**数万级 execute QPS**；**50k execute QPS 很可能需要 Redis 分片/Cluster（按活动分片）或更强的单机（高主频、独占 CPU、关闭透明大页、AOF 与业务盘分离）**，这已是架构迭代项（见 README）。
- API 侧：单实例 Tomcat `max-threads=200`，每次 execute 是 1 次 Redis RTT（~0.2–1 ms）+ JSON/序列化开销；理论上限 `200 / 0.001s = 200k QPS`，但实际受 JVM GC、CPU、连接池与 Redis 延迟影响，单实例经验值在 5k–20k QPS 量级，**50k 总 QPS 通常需要 3–8 个 API 副本 + LB**。
- 单 VM 上所有组件共享 CPU/内存/网卡：Nginx、API JVM、Worker JVM、Redis、MySQL、Kafka 同时争抢。生产 50k 目标建议：
  - **不要把 Redis、MySQL、Kafka 与压测客户端塞在同一台机器**；最低配：独立压测机（k6，8C+）、独立缓存机（Redis，8C+ 高主频/大内存）、独立 API 机（8–16C × 2–4 台，或单机 32C+ 评估）、MySQL/Kafka 视订单量独立部署；
  - 若必须单机演示，16C/32G+ 是起步，实测很可能达不到 50k execute QPS，应以实测数据为准并如实汇报口径。

### 容量估算表（模板，实测后填写）

| 场景 | `RATE`(迭代/s) | 总 HTTP RPS | execute P50/P95/P99 | 成功/拒绝(sold_out/其他) | 落单 P95 | API CPU | Redis CPU | 结果 |
|---|---|---|---|---|---|---|---|---|
| Smoke | 200 | ~450 | 待填 | 待填 | 待填 | | relay | |
| Baseline | 1000 | | | | | | | |
| Target-1 | 5000 | | | | | | | |
| Target-2 | 10000 | | | | | | | |
| Target-3 | 20000 | | | | | | | |

---

## 4. 调优清单（按优先级）

### 4.1 先定位瓶颈，再调参

压测时用 Grafana + 宿主机工具定位：

```bash
docker stats --no-stream
top -H -p $(pgrep -f seckill-api | head -1)     # JVM 线程
pidstat -u -w -d 1                              # CPU、上下文切换、磁盘
redis-cli --latency-history -h 127.0.0.1        # 容器内或宿主机
docker compose logs --tail=50 api worker kafka
```

- **Redis 单核 100%**（`docker stats`）→ Redis 瓶颈：优化 Lua 命令数、分片/升级 CPU/独占部署，减少非必要 key 访问（注意不要为性能牺牲正确性）。
- **API CPU 高、GC 暂停长** → 优化 JVM/扩容副本/降低日志级别（生产 INFO，`org.apache.kafka: WARN`）。
- **Tomcat 线程全忙且 P99 抬高** → Redis RTT 上升或 GC/CPU 饱和；先查 Redis 延迟与 CPU 争抢，其次才加线程。
- **Nginx 成为瓶颈** → 增加 Nginx worker（默认 auto）/多 Nginx 或前置 LB；`limit_req` 对单 IP 的限流不适合直接压测（k6 单 IP）；压测时建议直连 API 或放宽 `NGINX_IP_RATE`。
- **MySQL/Kafka 写入瓶颈** → 只影响落单速度，不影响预占；观察 Kafka lag、Hikari active、MySQL iostat；增加 `SECKILL_KAFKA_CONSUMER_CONCURRENCY`（≤分区数）、worker 副本、批量消费（当前单条落库，量大时可迭代 batch）。

### 4.2 内核与宿主

```sysctl
net.core.somaxconn = 65535
net.ipv4.tcp_max_syn_backlog = 65535
net.ipv4.ip_local_port_range = 10240 65000
net.ipv4.tcp_tw_reuse = 1
net.core.rmem_max = 16777216
net.core.wmem_max = 16777216
net.ipv4.tcp_rmem = 4096 87380 16777216
net.ipv4.tcp_wmem = 4096 65536 16777216
fs.file-max = 200000
vm.overcommit_memory = 1
vm.swappiness = 1
```

- 关闭透明大页（THP）对 Redis 延迟抖动有帮助：`echo never > /sys/kernel/mm/transparent_hugepage/enabled`。
- 容器 `ulimits.nofile` 已为 Nginx 设置 65535；API/Worker 可用 `docker compose` 的 `ulimits` 或宿主机 `LimitNOFILE` 提高（默认 Docker 限制可能为 1024/65536，视 daemon 配置）。
- Redis 持久化：`appendfsync everysec` 已配置。压测写入量大时 AOF rewrite 会 fork 并占用磁盘，建议把 `/var/lib/docker` 放在 SSD 并预留足够空间；极限压测可临时评估 `appendfsync` 策略，但生产不要关闭 AOF（丢事件/库存状态）。

### 4.3 Nginx

- `worker_processes auto`、`worker_connections 16384`（已配置），`ulimits.nofile 65535`（已配置）；宿主机连接跟踪/端口范围见上。
- upstream `keepalive 128` 已配置；若 API 多副本，把 `API_UPSTREAM` 扩展为多 server 或增加独立 LB（当前模板是单 `server ${API_UPSTREAM}`，可用逗号/多副本方式改造，或让 `API_UPSTREAM` 指向内部 LB/DNS）。
- IP 限流参数按真实用户分布调整：CDN/NAT 后大量用户共享出口 IP，`NGINX_IP_RATE` 过小会误伤；高防场景放在云 LB/WAF。

### 4.4 JVM / 应用

- 默认 `-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC`；高吞吐可评估 `-XX:+UseZGC`（需容器内存余量）或调 `-XX:MaxGCPauseMillis=50`、`-Xms`=`-Xmx`（配合容器内存限制）。
- 容器内存限制要与 `MaxRAMPercentage` 及 Redis/Kafka 堆总和匹配，避免 OOM killer；见 `.env` 中 `JAVA_OPTS_API` / `JAVA_OPTS_WORKER`。
- 连接池：`REDIS_POOL_MAX_ACTIVE`（默认 64）应 ≥ Tomcat 线程在 Redis 上的并发需求，但过大无益且占 Redis 连接；`DB_POOL_MAX` 在热点路径不参与，主要服务登录/结果查询/管理端，默认 50 足够，注意 MySQL `max_connections=300` 上限。
- 日志：生产用 `SPRING_PROFILES_ACTIVE=docker`（JSON）且 root INFO；压测时不要在 DEBUG 打每请求日志（`logging.level.com.seckill=INFO`）。`TraceIdFilter` 只设置 MDC，无额外 I/O。
- 本地限流 `SECKILL_LOCAL_RATE_LIMIT`（默认 5000/s/实例）是过载保护，不是性能上限；压测单实例 > 5000/s 时需调高，否则会看到大量 `rate_limited`（429）而非真实容量。多副本时总准入 = 副本数 × 该值。
- Caffeine 活动缓存 TTL 2s 足够；`/activity/list` 在压测中若被大量请求，考虑前置 CDN/静态化（当前为动态接口）。

### 4.5 Redis

- 独占 CPU/内存、`maxmemory-policy noeviction`、AOF 保留；`hz 20` 已调高以更及时清理过期 key。
- key 都有 TTL（path 30s、limit 1s、运行态 `expireAt`），不会无限增长；`limit` key 数量 = 活跃用户数（1s 过期），活动高峰时注意 `INFO keyspace` 的 expires 数量。
- 监控 `used_memory`、`latency_percentiles_usec`、`instantaneous_ops_per_sec`、AOF rewrite 次数、`evicted_keys`（必须为 0）。
- 进一步优化（迭代项）：按活动分片库存 key 降低单 key 串行化；`redis.call('TIME')` 每个 execute 调用一次，无法省略（保证窗口一致性）；Lua 先 `SISMEMBER` 再判空可改为先判 `empty` 减少售罄后的命令数（当前 Lua 已是 `SISMEMBER → EXISTS empty`，售罄后每个重复用户仍会先 SISMEMBER，真实高压下可评估顺序权衡——但重复购买语义优先，改动需同步测试）。

### 4.6 Kafka / Worker / MySQL

- 热点预占不依赖 Kafka/MySQL 的同步响应（用户拿到 `QUEUING` 即成功），所以落单链路可以"慢一点但最终追平"；确保 Stream 长度、Kafka lag、DLT 指标纳入压测观测。
- `SECKILL_RELAY_BATCH_SIZE`（200）与 `MAX_BATCHES`（20）影响 Relay 单轮吞吐；若 Stream 积压，优先看 Kafka 发送延迟与 worker CPU。
- Kafka：单机 KRaft 堆 `KAFKA_HEAP_OPTS`（默认 512M，重压可调 1–2G），分区 12 与消费并发 3 是起点；`SECKILL_KAFKA_PARTITIONS` 必须与 `KafkaTopicConfig` 的 `NewTopic` 一致，且主题只在首次创建时生效（改分区需重建主题或手工 `--alter`）。
- MySQL：热点写入只有中奖订单（通常远小于请求量）；`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1` 保证持久性；大机器可调 `innodb_buffer_pool_size`。确认 `t_seckill_order` 的索引覆盖查询（已有唯一键与 `activity_id,status`、`status,create_time`、`user_id,create_time` 索引）。

### 4.7 k6 侧

- `PRE_VUS` 不够时 k6 会扩容 VU 并报 `dropped_iterations`；保证 `MAX_VUS` 足够大（按 `RATE × 平均迭代耗时` 估算，`PRE_VUS` 覆盖稳态）。观察 k6 输出的 `dropped_iterations` 应为 0。
- 单台 k6 机器可能先达到自身 CPU/网络上限（`k6` 进程 CPU 100% 或网络打满）；用多台 k6 / k6 operator，或缩短链路（先测 execute 单独容量：可以临时用简化脚本/`RATE` 调大 `STOCK`）。
- 压测机与服务器同 VPC/同可用区，避免跨公网 RTT 干扰；关闭压测机的 TLS/代理开销，直连内网地址。

---

## 5. 阶梯压测计划（建议 SOP）

1. **冒烟**：`RATE=200, DURATION=15s, STOCK=500` → 确认脚本可跑、阈值通过、stats 一致。
2. **基线**：`RATE=1000, DURATION=120s, STOCK=200000, PAY_RATE=0.2`（足够库存保证大部分成功路径被测）→ 记录 API/Redis/Worker CPU、P50/P95/P99、订单创建速率、Stream 长度。
3. **阶梯**：1000 → 2000 → 5000 → 10000 → 20000 → … 每档 2–5 分钟，档间休息 30–60s 让链路排空；每次记录：
   - k6：`http_req_duration`、`seckill_execute_duration`、`seckill_success_total`、`seckill_rejected_total`、`dropped_iterations`、`order_create_wait_ms`；
   - Prometheus/Grafana：QPS、P99、5xx、`seckill_requests_total{result}`、订单落库速率、Relay 积压、一致性、CPU/内存；
   - 正确性校验 SQL/stats。
4. **找到拐点**：某个指标先突破 SLA（如 execute P99 > 800ms 或 5xx > 1% 或 Redis CPU ≈ 100%）时的 QPS 即当前配置容量；优化后再测。
5. **售罄场景专项**：`STOCK=1000`、`RATE` 拉高，测"少量成功 + 大量售罄拒绝"的吞吐（真实秒杀主场景），确认售罄后响应极快且无异常。
6. **故障演练**（可选，压测中）：在 `RATE=1000` 稳定时分别重启 api/worker/redis/kafka，观察指标与恢复时间，验证 §RUNBOOK 中的行为。

---

## 6. 常见压测现象与原因

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 大量 `409/4006 sold_out` | `STOCK` 小于成功总数，或已被前一轮消耗 | 增大 `STOCK` 或新建活动；属于正常业务拒绝 |
| 大量 `429/4008 rate_limited` | 单实例本地限流 `SECKILL_LOCAL_RATE_LIMIT` 或 Nginx IP 限流（走 nginx 时所有请求同 IP），或用户限流（每迭代新用户不会触发） | 压测环境调高 `SECKILL_LOCAL_RATE_LIMIT`；直连 API 或放宽 `NGINX_IP_RATE` |
| `dropped_iterations` > 0 | k6 `MAX_VUS` 不足或 k6 自身过载 | 提高 `MAX_VUS`/`PRE_VUS`，独立压测机，多 k6 实例 |
| `http_req_failed` 升高且 5xx 多 | 服务端饱和或 Redis/熔断 | 看 Grafana 与 RUNBOOK §2.3/§2.4，降低 `RATE` 找拐点 |
| `order_create_wait_ms` 高但 execute 正常 | 落单链路（Relay/Kafka/MySQL）慢或积压 | 看 Stream 长度、Kafka lag、MySQL/Worker 指标，调大消费并发/worker 资源 |
| 压测后 stats `consistent=false` | 有取消/超时回滚失败或数据异常 | 按 RUNBOOK §2.5 排查，等对账任务补偿 |
| execute P99 随 `RATE` 突增 | 队列效应/GC/Redis 排队/CPU 争抢 | 用 `docker stats`/`pidstat`/Redis latency 定位瓶颈，按 §4 调优 |
| 结果轮询超时（`orderTimeout`） | 链路中断或 `SECKILL_PAYMENT_TIMEOUT` 等配置 | 查 Relay/Kafka/worker 日志与指标 |
