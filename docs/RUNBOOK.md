# 运维手册（RUNBOOK）

适用对象：负责部署、值班与故障处置的工程师。所有命令默认在仓库根目录执行，且 `.env` 已存在。

约定：`DC="docker compose"`。观测 profile 启动后 Grafana 面板为 *Seckill Platform Overview*，Prometheus 地址 `http://127.0.0.1:9090`。

---

## 1. 告警速查表

| 告警 | 含义 | 严重度 | 初始动作 |
|---|---|---|---|
| `SeckillApiDown` | Prometheus 30s 抓不到 api | critical | `docker compose ps api` → `docker compose logs --tail=200 api`；参考 §2.1 |
| `SeckillWorkerDown` | 抓不到 worker | critical | `docker compose ps worker` → 日志；参考 §2.2 |
| `SeckillApiHigh5xxRate` | API 5xx 比例 >5% 持续 2m | warning | 区分 503（Redis/熔断/饱和）与 500（DB/代码异常）；参考 §2.3 |
| `SeckillCircuitBreakerOpen` | Redis 热路径熔断打开 | critical | Redis 健康与延迟；参考 §2.4 |
| `SeckillConsistencyMismatch` | 对账发现不变量破坏 | critical | 查 worker `Consistency violation` 日志与活动 stats；参考 §2.5 |
| `SeckillRelayBacklog` | Stream 长度 >10000 持续 2m | warning | Kafka/worker 状态；参考 §2.6 |
| `SeckillRelayPendingStuck` | Stream PEL >1000 持续 2m | warning | Relay 日志；参考 §2.6 |
| `SeckillRollbackFailures` | 5m 内取消回滚失败 | warning | Redis 可用性与运行态是否已过期；参考 §2.7 |
| `SeckillDeadLetterActivity` | 5m 内有事件进入 DLT/补偿路径 | warning | 查 worker 日志与 DLT 主题；参考 §2.8 |
| `SeckillNoOrdersButReservations` | 5m 有预占成功但没有新订单 | warning | 链路是否卡住（Relay/Kafka/消费）；参考 §2.9 |

> Prometheus 自身不会发通知。请将告警接入 Alertmanager 或把 `deploy/prometheus/alerts.yml` 规则导入 Grafana Alerting 并配置通知渠道。

---

## 2. 告警处置

### 2.1 API 不可用（SeckillApiDown）

```bash
docker compose ps
docker compose logs --tail=200 api
docker compose exec -T nginx wget -qO- http://api:8080/actuator/health || true
```

常见原因与处理：

- 启动失败：`JWT_SECRET must be set...`、`ADMIN_PASSWORD must be at least 8 characters`、DB/Redis 连接失败、Flyway 校验失败 → 修正 `.env`/依赖后 `docker compose up -d api`。
- 进程被 OOM kill（`docker inspect $(docker compose ps -q api) --format '{{.State.OOMKilled}}'`）→ 查看 JVM 堆指标，降低 `JAVA_OPTS_API` 的 `MaxRAMPercentage` 或增加容器内存限制/宿主机内存；检查是否有大响应或缓存膨胀。
- 健康检查失败：`/actuator/health/readiness` 包含 `db`、`redis`；先修依赖。
- 若为发布导致：按 [DEPLOYMENT.md](DEPLOYMENT.md#回滚) 回滚镜像。

### 2.2 Worker 不可用（SeckillWorkerDown）

Worker 宕机不影响预占（API 只写 Redis Stream），但订单不会落库、超时/对账任务停止。Redis Stream 在 AOF 中持续积累，**不会丢事件**，但应尽快恢复。

```bash
docker compose ps worker
docker compose logs --tail=300 worker
docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
```

常见原因：Kafka 未就绪导致 `Topics not found`、MySQL 连接失败、DLT 无限重试占用日志、Redis 连接失败。修复依赖后 `docker compose up -d worker`。恢复后观察 `seckill_relay_stream_length` 持续下降到接近 0，`seckill_orders_total{outcome="created"}` 增长。

### 2.3 API 5xx 比例升高

先在 Grafana 看 `http_server_requests_seconds_count{status=~"5.."}` 的构成（500 vs 503）：

- **503 / `code=5000` 为主**：来自 `SYSTEM_BUSY`——Redis 熔断打开/ Redis 调用异常超时（指标 `seckill_requests_total{result="circuit_open"|"system_busy"}`）、活动预热/结束的 Redis 操作失败。按 §2.4 排查 Redis。若为流量超过 Tomcat 处理能力导致排队/超时，短期可提升 `TOMCAT_MAX_THREADS`/增加 API 副本，并确认 Nginx IP 限流与 `SECKILL_LOCAL_RATE_LIMIT` 符合预期（本地限流拒绝返回 `429 / 4008`，指标 `result="rate_limited"`，不是 503）。
- **500 / `code=5001` 为主**：查看 api 日志中的 `ERROR` 与堆栈，通常是数据库连接失败/慢查询/代码异常。检查 `docker compose logs api | grep -A20 "ERROR"`；确认 MySQL healthy、Hikari 连接池指标（`hikaricp_connections_*`）。

```bash
docker compose logs --tail=500 api | grep -E "ERROR|WARN" | tail -50
docker compose exec -T api curl -fsS http://127.0.0.1:8080/actuator/prometheus | grep -E "seckill_requests_total|seckill_circuit_open|hikaricp_connections_active|tomcat_threads_busy"
```

### 2.4 Redis 熔断打开（SeckillCircuitBreakerOpen）

熔断器保护 API 不在 Redis 故障时堆积线程：打开期间秒杀返回 `503 / code=5000`，指标 `seckill_requests_total{result="circuit_open"}` 增长；`wait-open-seconds`(10s) 后进入半开试探。

```bash
docker compose ps redis
docker compose logs --tail=100 redis
docker compose exec -T redis redis-cli PING
docker compose exec -T redis redis-cli INFO server | grep -E "redis_version|uptime_in_seconds"
docker compose exec -T redis redis-cli INFO memory | grep -E "used_memory_human|maxmemory_human|maxmemory_policy"
docker compose exec -T redis redis-cli INFO persistence | grep -E "aof_enabled|aof_last_write_status|aof_rewrite_in_progress"
docker compose exec -T redis redis-cli SLOWLOG GET 10
```

- `NOAUTH`/连接拒绝：检查 `REDIS_PASSWORD` 是否在 redis 与 api/worker 间一致，是否 Redis 正在重启。
- `OOM command not allowed` / `maxmemory` 打满：策略为 `noeviction`，写命令会失败。**不要改淘汰策略**。临时处理：确认无过期 key 堆积（`INFO keyspace`、`--scan --pattern 'seckill:path:*'`），必要时扩容 `REDIS_MAXMEMORY`/宿主机内存并重启 redis；若活动已结束可清理已过期运行态（`expireAt` 到期会自动清除；可对已结束活动手工删除 `stock/sold/empty/meta/path/limit/released` key，但必须确认无补偿任务依赖）。
- 慢查询/延迟高：确认是否有大 key（`redis-cli --bigkeys`）、AOF rewrite 期间的 fork/磁盘抖动、宿主机 CPU 争抢（`docker stats`）。压测流量下需按 [LOAD_TESTING.md](LOAD_TESTING.md) 调优。
- Redis 恢复后熔断自动半开；观察 `seckill_circuit_open` 回到 0。

### 2.5 一致性异常（SeckillConsistencyMismatch）

对账任务（每 60s）发现某个 `PREHEATED` 且未结束的活动不满足 `剩余库存 + 有效订单数(UNPAID+PAID) == 初始库存`，或 `sold` 集合小于 `有效订单+已取消订单`。

```bash
docker compose logs --tail=300 worker | grep -E "Consistency violation|Reconcile"
# 活动统计（管理员 token 见 README）
curl -s http://127.0.0.1/admin/activities/<id>/stats -H "Authorization: Bearer $ADMIN_TOKEN"
docker compose exec -T redis redis-cli GET seckill:stock:<id>
docker compose exec -T redis redis-cli SCARD seckill:sold:<id>
docker compose exec -T redis redis-cli HGETALL seckill:meta:<id>
docker compose exec -T redis redis-cli SCARD seckill:released:<id>
docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" -e "SELECT status, COUNT(*) FROM t_seckill_order WHERE activity_id=<id> GROUP BY status;"'
```

常见原因与判定：

1. `remaining + active < initial`（少库存）：存在已取消订单未成功回补。看 `seckill_orders_rollback_failed_total` 与日志 `Failed to release stock`；对账（最近 24h 已取消订单，每批 500）会自动重试，Redis 正常后应在数个周期内恢复。若订单超过 24h 才取消，不在补偿窗口内，需要人工按 token `order:{orderId}` 调回滚（或接受该库存永久少卖）。
2. `remaining + active > initial`（超卖迹象）：可能有人工误操作/重复回补/Redis 数据被非正常修改；先确认 `released` 集合与回滚日志。**立即结束活动**（`POST /admin/activities/{id}/end`）并评估已创建订单（DB 唯一键保证同一用户不重复，但总订单可能超过初始库存）。
3. 日志 `preheated but Redis stock key is missing`：运行态被清空/过期（例如预热时 `expireAt` 计算异常、人为 `FLUSHDB`、或 Redis 从旧备份恢复）。若活动仍在售卖，应立即结束活动避免 `-6 ACTIVITY_NOT_READY` 影响用户，并核对 Redis 恢复策略；活动结束后告警会自然消退（审计只覆盖未结束活动）。
4. `soldSet < active + canceled`：`sold` 集合被部分清理或预热复用异常；此时重复购买防护变弱，但 DB 唯一键仍兜底。记录并考虑结束活动。

处理后在 Grafana 确认 `seckill_consistency_mismatches` 回到 0，并在值班记录中登记活动 id、订单样本与根因。

### 2.6 Relay 积压 / Pending 卡住

```bash
docker compose logs --tail=300 worker | grep -iE "relay|kafka|pending|claim|dlt"
docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic seckill.order.create.v1
docker compose exec -T kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group seckill-order-worker
docker compose exec -T redis redis-cli XLEN seckill:stream:orders
docker compose exec -T redis redis-cli XINFO GROUPS seckill:stream:orders
docker compose exec -T redis redis-cli XPENDING seckill:stream:orders seckill-order-relay
```

- Kafka 不可用/分区不可写：`docker compose logs kafka`，检查磁盘（Kafka 日志目录卷）、堆内存与 KRaft quorum；Kafka 恢复后 Relay 自动重试并追平（不会 ACK 失败消息）。
- 消费者慢（DB 慢、锁等待）：看 `seckill_orders_total{outcome="created"}` 速率与 Hikari 指标、MySQL 慢日志；Kafka consumer group lag 增长说明消费落后，可增加 `SECKILL_KAFKA_CONSUMER_CONCURRENCY`（≤ 分区数）或 worker 副本。
- Pending 长期不降且无 failed 日志：确认是否有旧 consumer 名残留的 pending 条目——认领者每 30s 会接管空闲 >60s 的条目，最多等待约 90s；若 worker 刚重启，等待一个认领周期并观察 `XINFO GROUPS` 的 pending 数下降。
- 毒丸消息：日志含 `poison` / `dead-letter`，检查 DLT 主题；通常由手工向 Stream 写入坏数据或旧版本事件 schema 不兼容导致。

### 2.7 取消回滚失败（SeckillRollbackFailures）

含义：订单已成功取消（DB 已提交 `CANCELED`），但 Redis 回滚 `order:{orderId}` 这次失败（Redis 异常或运行态 key 已不存在）。

```bash
docker compose logs --tail=300 worker api | grep -E "Failed to release stock|runtime state missing|rollback"
docker compose exec -T redis redis-cli SISMEMBER seckill:released:<activityId> "order:<orderId>"
docker compose exec -T redis redis-cli EXISTS seckill:meta:<activityId>
```

- Redis 当时不可用：恢复后对账任务会自动重试（最近 24h 已取消订单），确认 `seckill_consistency_mismatches=0`。
- 运行态已过期/不存在（活动结束超过宽限期或 key 被清理）：不会回补（`-1`），属于设计内的放弃；若活动仍在进行中，说明运行态异常，按 §2.5 处理。
- `SECKILL_RESERVATION_GRACE_DAYS` 太小（例如短于支付超时+对账窗口）会导致取消回补时运行态已过期，确保宽限期 > `SECKILL_PAYMENT_TIMEOUT_MINUTES` 且 ≥ 1 天。

### 2.8 事件进入 DLT（SeckillDeadLetterActivity）

```bash
docker compose logs --tail=500 worker | grep -E "DLT|Dead event|dead-letter|Poison|Malformed"
# 查看 DLT 主题消息（只读消费，不提交到业务 group）
docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic seckill.order.create.v1.DLT \
  --from-beginning --max-messages 20 --timeout-ms 5000
```

- 主消费者因 MySQL 短暂不可用把事件重试 3 次后转入 DLT：DLT 消费者会无限重试（2s 间隔），MySQL 恢复后逐条回补库存并移出 `sold`（用户可重试购买）。观察 `seckill_dlt_processed_total` 中 `rolled_back` 增长、`failed_exception` 是否停止增长。
- DLT 消费者长期失败（`failed_exception` 增长）：看 worker 日志异常根因（Redis 不可用、活动缺失等）。`failed_activity_missing` / `failed_runtime_missing` 表示回补失败，需要人工评估（用户被扣了库存但没有订单且无法自动恢复）。
- 解析失败（`unparseable`）：事件 JSON 损坏，DLT 消费者只能丢弃并记录；排查写入方。
- 若短时间内大量事件进入 DLT（例如 MySQL 故障数分钟），恢复后 DLT 消费者会逐条补偿，用户需要重新秒杀；评估是否对受影响用户公告。

### 2.9 有预占成功但没有订单落库（SeckillNoOrdersButReservations）

条件：5 分钟内 `seckill_requests_total{result="success"}` 增长，但 `seckill_orders_total{outcome="created"}` 无增长。说明链路 `Redis Stream → Relay → Kafka → OrderCreateConsumer → MySQL` 中断。

按顺序检查：

1. `docker compose ps worker`，日志中是否有 Relay 启动/报错。
2. `redis-cli XLEN seckill:stream:orders` 是否持续增长（>0 且不降）；`XINFO GROUPS` 的 `pending`、`last-delivered-id` 是否推进。
3. Kafka 主题是否存在且分区正常；consumer group `seckill-order-worker` 是否有成员在线、lag 是否增长。
4. worker 日志是否有连续异常（MySQL 连接失败、反序列化失败、`KafkaProducer` 超时）。
5. 若刚过活动高峰，指标窗口 5 分钟可能滞后；确认 Grafana 时间范围与实际成功量。

修复对应依赖后验证 `seckill_relay_stream_length` 回落、`seckill_orders_total{outcome="created"}` 增长、`/seckill/result/{activityId}` 对已预占用户返回 `ORDER_CREATED`。

---

## 3. 重大故障演练手册

### 3.1 Redis 宕机

**影响**：秒杀、path、活动读（缓存未命中时）、回滚、Relay 全部受阻；API 熔断返回 503；取消/支付/订单查询仍可用（DB）。

**步骤**：

1. 确认 `docker compose ps redis` 与 `docker logs redis`；不要执行 `FLUSHALL`。
2. 若是容器退出：`docker compose start redis`；等待 AOF 加载完成（`INFO persistence` 中 `loading:0`）。
3. 检查数据完整性：关键活动 `GET seckill:stock:{id}`、`SCARD seckill:sold:{id}`、`XLEN seckill:stream:orders`、`XINFO GROUPS`。
4. 观察 API 熔断恢复（`seckill_circuit_open=0`）、worker Relay 追平、对账指标归零。
5. 若 AOF 受损无法启动：保留损坏的卷数据副本（`docker run --rm -v seckill_redis_data:/data -v /tmp:/backup alpine tar -czf /backup/redis-corrupt.tgz -C /data .`），评估从最近备份恢复（`scripts/restore.sh`），接受备份点之后的预占回退并按 §2.5 对账。

### 3.2 Kafka 宕机

**影响**：预占仍成功但订单延迟；Stream 积压；DLT 不可用。若 MySQL 也同时不可用，主消费者重试后会把事件转入 DLT（Kafka 不可用时转入失败会触发容器重试而非丢失，但需关注日志）。

**步骤**：`docker compose logs kafka` 查磁盘/内存/KRaft 错误 → 释放磁盘或调大 `KAFKA_HEAP_OPTS` → `docker compose up -d kafka` → 确认两个主题存在且 leader 正常 → 观察 `seckill_relay_stream_length` 下降与订单增长。

### 3.3 MySQL 宕机

**影响**：新订单无法落库（Kafka 重试后进 DLT）；活动/订单读接口报错；预热/结束等管理操作失败；秒杀预占仍可用。

**步骤**：

1. `docker compose logs mysql` 查错误（磁盘满、OOM、崩溃）。
2. 恢复后确认 Flyway 无待执行迁移、`docker compose ps mysql` healthy。
3. 观察 worker 日志 DLT 补偿进度与 `seckill_dlt_processed_total`；`seckill_consistency_mismatches` 应在补偿完成后归零。
4. 若宕机时间较长、DLT 积压大量事件，通知受影响的成功预占用户重新参与（他们已被移出 `sold`）。

### 3.4 流量洪峰 / 被刷

- 看 Nginx 日志状态码分布与来源 IP：`docker compose logs nginx | jq -r 'select(.status==429) | .remote_addr' | sort | uniq -c | sort -rn | head`。
- 通过 `.env` 调整 `NGINX_IP_RATE` / `NGINX_IP_BURST` / `NGINX_CONN_PER_IP` 后 `docker compose up -d nginx`（envsubst 在容器启动时渲染）；或在云 LB/WAF 层封禁 IP。
- 确认 `seckill_requests_total{result="rate_limited"}` 与 `sold_out` 占主导，而不是 `system_busy`（503）；若 503 增多，参考 §2.4/§2.3 扩容或限流。
- 不要随意提高 `SECKILL_LOCAL_RATE_LIMIT` 超过机器实际处理能力；这只会把压力转成线程堆积和超时。

### 3.5 磁盘/内存告警

- `docker system df`、`df -h`、`docker stats --no-stream`。
- 日志：compose 已限制 `json-file` 20m×5；若仍增长检查是否有其他容器或系统日志。
- Kafka 日志保留 `KAFKA_LOG_RETENTION_HOURS`（72h）与 Stream 长度共同占用磁盘；Stream 积压时优先修 Relay。
- 备份目录 `backups/` 按保留策略清理旧目录；异地备份后删除本地。
- 内存：`vm.overcommit_memory=1`；Redis `maxmemory` + Kafka 堆 + 两个 JVM（`MaxRAMPercentage=75`）+ MySQL 总和需小于宿主机内存并留出 OS 余量；否则 OOM killer 可能杀进程（`dmesg -T | grep -i oom`）。

---

## 4. 常用命令清单

```bash
# 状态 / 日志 / 资源
docker compose ps
docker compose logs -f --tail=200 api worker
docker stats --no-stream

# Redis
docker compose exec -T redis redis-cli INFO memory
docker compose exec -T redis redis-cli --scan --pattern 'seckill:stock:*'
docker compose exec -T redis redis-cli XINFO GROUPS seckill:stream:orders
docker compose exec -T redis redis-cli XPENDING seckill:stream:orders seckill-order-relay

# Kafka
docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe
docker compose exec -T kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group seckill-order-worker

# MySQL
docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" -e "SELECT COUNT(*) FROM t_seckill_order;"'

# 指标（内部）
docker compose exec -T api curl -fsS http://127.0.0.1:8080/actuator/prometheus | grep -E "seckill_|http_server_requests"
docker compose exec -T worker curl -fsS http://127.0.0.1:8081/actuator/prometheus | grep -E "seckill_"

# 备份 / 恢复 / 冒烟
./scripts/backup.sh
./scripts/restore.sh backups/<timestamp> --yes
python3 scripts/smoke_test.py
```
