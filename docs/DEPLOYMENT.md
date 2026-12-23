# 部署与运维指南

本文档面向在单台 Linux VM 上用 Docker Compose 部署本系统的运维/开发人员。首次部署请严格按顺序执行。

## 1. 环境准备

| 项 | 要求 |
|---|---|
| OS | Linux x86_64（Ubuntu 22.04/24.04、Debian 12、Rocky 9 等） |
| Docker | Engine 24+，Compose v2 插件（`docker compose version`） |
| 端口 | 对外仅 `HTTP_PORT`（默认 80）；观测端口默认绑定 `127.0.0.1` |
| 资源（最低运行） | 4 vCPU / 8 GB RAM / 20 GB 磁盘 |
| 资源（50k QPS 压测目标） | 16 vCPU+（高主频）/ 32 GB+ RAM / SSD / 10 Gbps 网卡，且压测客户端独立机器 |

基础软件：

```bash
# Ubuntu 示例（Docker 官方脚本）
curl -fsSL https://get.docker.com | sh
sudo usermod -aG docker "$USER" && newgrp docker
docker compose version
```

内核/网络建议（高并发压测前）：

```bash
# /etc/sysctl.d/99-seckill.conf
net.core.somaxconn = 65535
net.ipv4.tcp_max_syn_backlog = 65535
net.ipv4.ip_local_port_range = 10240 65000
net.ipv4.tcp_tw_reuse = 1
fs.file-max = 200000
vm.overcommit_memory = 1
vm.swappiness = 1
# sudo sysctl --system
```

## 2. 获取代码与配置

```bash
git clone <your-repo-url> seckill-platform
cd seckill-platform
./scripts/init-env.sh          # 从 .env.example 生成 .env，随机密钥，权限 600
chmod 600 .env
```

- **不要**把 `.env` 提交到 Git（`.gitignore` 已忽略）。
- 若手动编辑 `.env`，请确认：
  - `JWT_SECRET` ≥ 32 字节（建议 `openssl rand -base64 48`）；
  - `ADMIN_PASSWORD` ≥ 8 位；
  - `MYSQL_*` / `REDIS_PASSWORD` 均非 `change-me`；
  - `OBS_BIND=127.0.0.1`（除非有防火墙保护）。
- 生产环境确认 `FLYWAY_LOCATIONS` 未设置（或为 `classpath:db/migration`），**不要**加载 `classpath:db/seed`。

## 3. 首次部署

```bash
# 1) 构建镜像并启动核心栈
docker compose up -d --build

# 2) 等待全部 healthy（首次构建 Java 镜像需下载 Maven 依赖，视网络 3-10 分钟）
docker compose ps
# 期望：mysql / redis / kafka / api / worker / nginx 均为 running (healthy)

# 3) 查看启动日志（确认 Flyway 迁移、管理员创建、Relay consumer group 创建）
docker compose logs api    | grep -E "Started SeckillApiApplication|Flyway|Admin user|ERROR"
docker compose logs worker | grep -E "Started SeckillWorkerApplication|Consumer group|ERROR"

# 4) 配置与状态自检
curl -fsS http://127.0.0.1:${HTTP_PORT:-80}/activity/list | python3 -m json.tool | head -20

# 5) 端到端冒烟测试（创建商品/活动、预热、注册两个用户、秒杀、支付、取消、校验一致性、结束活动）
python3 scripts/smoke_test.py
# 期望最后输出：Smoke test PASSED
```

> 冒烟测试会对运行中的栈写入少量测试数据（商品、活动、用户），不影响正式业务数据；如不希望保留，可在测试后手工清理或使用独立测试库。

### 首次部署验证

| 检查 | 命令 | 期望 |
|---|---|---|
| 容器健康 | `docker compose ps` | 6 个核心容器 healthy |
| MySQL 表结构 | `docker compose exec mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" -e "SHOW TABLES;"'` | `flyway_schema_history`、`t_user`、`t_goods`、`t_seckill_activity`、`t_seckill_order` |
| Redis 策略 | `docker compose exec redis redis-cli INFO memory \| grep maxmemory_policy` | `noeviction` |
| Redis AOF | `docker compose exec redis redis-cli INFO persistence \| grep -E "aof_enabled\|aof_rewrite_in_progress"` | `aof_enabled:1` |
| Kafka 主题 | `docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list` | `seckill.order.create.v1`、`seckill.order.create.v1.DLT` |
| 边缘屏蔽 Actuator | `curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:${HTTP_PORT:-80}/actuator/health` | `404` |
| 未认证请求 | `curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:${HTTP_PORT:-80}/seckill/path/1` | `401` |
| 冒烟测试 | `python3 scripts/smoke_test.py` | `Smoke test PASSED` |

## 4. 可选 profile

```bash
# 观测：Prometheus + Grafana（端口只绑定 OBS_BIND，默认 127.0.0.1）
docker compose --profile observability up -d
# SSH 隧道访问
ssh -L 3000:127.0.0.1:3000 -L 9090:127.0.0.1:9090 <user>@<host>

# 负载测试（仅在需要时运行 k6 一次性容器）
RATE=2000 DURATION=30s ./scripts/loadtest.sh
```

## 5. 日常操作

```bash
# 查看状态与日志
docker compose ps
docker compose logs -f --tail=200 api worker

# 预热所有未结束的 DRAFT 活动
make preheat-pending
# 或指定活动
curl -s -X POST http://127.0.0.1/admin/activities/1/preheat -H "Authorization: Bearer $ADMIN_TOKEN"

# 查看活动统计与一致性
curl -s http://127.0.0.1/admin/activities/1/stats -H "Authorization: Bearer $ADMIN_TOKEN"

# 提前结束活动
curl -s -X POST http://127.0.0.1/admin/activities/1/end -H "Authorization: Bearer $ADMIN_TOKEN"
```

**活动上线 SOP**

1. 提前创建商品与活动（`startTime` 明显晚于当前时间，`status=DRAFT`）。
2. 活动开始前执行预热（建议至少提前 5–10 分钟，便于观察 Redis/指标），确认返回 `ready=true`、`phase` 为 `UPCOMING`（未到开始时间）或 `ONGOING`（已到开始时间）。
3. `GET /admin/activities/{id}/stats` 确认 `remainingStock == initialStock`、`consistent=true`。
4. 确认 Grafana 面板无告警；确认 API/Worker/Redis/MySQL/Kafka 健康。
5. 活动高峰期间关注：`seckill_requests_total`、秒杀接口 P95/P99、`seckill_relay_stream_length/pending`、`seckill_orders_total{outcome="created"}` 与成功预占的差值、一致性指标。
6. 活动结束：可等待 `endTime` 自动生效，或手动 `POST /admin/activities/{id}/end`。

## 6. 发布、升级与回滚

### 发布新版本

```bash
# 1) 拉取代码并审阅变更（尤其 db/migration 与配置项）
git pull
git log --oneline -5

# 2) 本地或 CI 验证
mvn -B -ntp test
./scripts/test-lua.sh

# 3) 构建带不可变版本 tag 的镜像（生产务必使用不可变 tag，不要依赖 latest）
export VERSION=1.0.1
docker build --build-arg MODULE=seckill-api    -t seckill-api:${VERSION}    .
docker build --build-arg MODULE=seckill-worker -t seckill-worker:${VERSION} .

# 4) 更新（单机单副本会短暂不可用，请在低峰执行；多副本 + LB 可滚动）
docker compose up -d --no-build api worker
```

> 当前 `docker-compose.yml` 中镜像 tag 固定为 `seckill-api:1.0.0` / `seckill-worker:1.0.0`。发布时请更新 `docker-compose.yml` 的 `image:`（或改为 `.env` 中的 `API_IMAGE` 等变量后再构建），并在变更记录中登记。API 无状态，多副本 + LB 可做到滚动零停机；单机单副本更新会有短暂 503/连接拒绝，请在低峰执行。

### 回滚

```bash
# 镜像回滚：切回上一版本 tag
# 1) 修改 docker-compose.yml 中 image tag（例如 1.0.0）
# 2) 使用本地已存在的旧镜像，不重新构建：
docker compose up -d --no-build api worker
docker compose ps
python3 scripts/smoke_test.py
```

数据库迁移回滚：Flyway 社区版不提供自动 undo。约定迁移**只增不改**；若新版本引入不兼容 schema 变更且必须回滚，使用升级前备份恢复到新库/原库：

```bash
./scripts/backup.sh                          # 升级前必做
# 回滚时：
./scripts/restore.sh backups/<upgrade-time-before> --yes
```

### 密钥轮换

| 变更 | 影响 | 操作 |
|---|---|---|
| `JWT_SECRET` | 所有已签发 token 立即失效，用户需重新登录 | 更新 `.env` → `docker compose up -d api` |
| `ADMIN_PASSWORD` | 仅影响首次创建；已有管理员密码不会被覆盖 | 用 SQL 更新（见下） |
| `REDIS_PASSWORD` | API/Worker/Redis 必须同时使用新密码 | 更新 `.env` → `docker compose up -d redis api worker`（Redis 数据保留在卷中） |
| `MYSQL_PASSWORD` / `MYSQL_ROOT_PASSWORD` | MySQL 镜像仅在初始化空数据卷时应用 `MYSQL_*` 环境变量 | 需在 MySQL 内 `ALTER USER` 并同步更新 `.env` 后重启 API/Worker |

修改管理员密码（示例）：

```bash
NEW_HASH=$(docker run --rm httpd:2.4-alpine htpasswd -bnBC 10 "" 'NewStrongPass!' | tr -d ':\n')
docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"' <<SQL
UPDATE t_user SET password='${NEW_HASH}' WHERE username='${ADMIN_USERNAME:-admin}' AND role='ADMIN';
SQL
# 校验 hash 以 $2y$ 开头，Spring Security BCrypt 可识别
```

## 7. 备份与恢复演练

### 备份

```bash
./scripts/backup.sh
# 产物：backups/<timestamp>/{mysql.sql.gz, redis-data.tar.gz, manifest.txt}
```

- MySQL：`mysqldump --single-transaction` 逻辑备份（不加表锁，不阻塞在线写入）。
- Redis：先 `BGREWRITEAOF` 等待完成，再打包 `/data/appendonlydir`（及 `dump.rdb` 若存在），保证快照自洽。
- 建议配置每日 cron（低峰）并同步到异地/对象存储；保留期按合规要求。示例：

```cron
0 4 * * * cd /opt/seckill-platform && BACKUP_DIR=/mnt/backups ./scripts/backup.sh >> /var/log/seckill-backup.log 2>&1
```

### 恢复（会覆盖当前数据）

```bash
# 1) 记录当前状态/如需先留底
./scripts/backup.sh
# 2) 恢复（脚本会自动停 api/worker/nginx，恢复 MySQL 与 Redis 卷，再拉起 nginx）
./scripts/restore.sh backups/20261223-040000 --yes
# 3) 验证
docker compose ps
python3 scripts/smoke_test.py
```

**演练建议（上线前在测试环境执行一次）**

1. 执行 `./scripts/backup.sh`，记录输出目录。
2. 用 `scripts/smoke_test.py` 或手工创建一个活动与若干订单。
3. 执行 `./scripts/restore.sh <backup-dir> --yes`。
4. 验证：`/activity/list` 恢复到备份时状态；冒烟测试通过；Redis 中备份后产生的测试 key 不再存在（`redis-cli DBSIZE` 与备份时一致量级）。
5. 验证 Redis AOF 已重建：`docker compose exec redis redis-cli INFO persistence | grep -E "aof_enabled|aof_rewrite_in_progress|aof_last_bgrewrite_status"`，期望 `aof_enabled:1`、`aof_rewrite_in_progress:0`。

> 恢复期间订单事件不会丢失：MySQL 恢复为备份时点后，Redis Stream 也恢复到同一快照；备份时点之后的预占/订单会随恢复回退，这是灾难恢复的预期语义。请结合业务窗口选择备份时点。

## 8. 安全加固清单

- [ ] 云安全组/防火墙只放行 `HTTP_PORT` 与 SSH；不对公网暴露 3306/6379/9092/8080/8081。
- [ ] 生产入口配置 HTTPS（云 LB/证书，或在前置 Nginx/Caddy 终结 TLS 后转发到本栈 `HTTP_PORT`）；当前 compose 内 Nginx 监听 80。
- [ ] `/admin` 建议在 LB/WAF 层加源 IP 白名单；管理员账号使用强密码。
- [ ] `API_DOCS_ENABLED=false`；未启用 `db/seed`；`CORS_ALLOWED_ORIGINS` 仅填写真实前端域名（或留空走同源）。
- [ ] `OBS_BIND=127.0.0.1`，Grafana 使用强密码；Prometheus 无认证，切勿直接暴露公网。
- [ ] `.env` 权限 600，备份文件目录权限 700，备份加密/异地保存。
- [ ] 启用主机防火墙与自动安全更新；定期更新基础镜像（`mysql:8.0.39`、`redis:7.2-alpine`、`nginx:1.27-alpine`、`apache/kafka:3.8.0`、`eclipse-temurin:17-jre-jammy`、`maven:3.9.6-eclipse-temurin-17`）。
- [ ] 配置 Docker 日志轮转（compose 已设置 `json-file` 20m×5）并对磁盘使用率告警。
- [ ] 告警通知渠道接入（Prometheus 需另配 Alertmanager；或将 `alerts.yml` 规则导入 Grafana Alerting）。

## 9. 排障速查

| 现象 | 排查 | 处理 |
|---|---|---|
| `api` 容器反复重启 | `docker compose logs api \| tail -100`；常见：`JWT_SECRET must be set...`、DB/Redis 连接失败、Flyway 校验失败 | 修正 `.env`；确认 mysql/redis healthy；Flyway 校验失败不要手改已应用迁移 |
| `worker` 启动失败 `Topics not found` | Kafka 未就绪或 `KafkaTopicConfig` 创建失败 | 确认 kafka healthy；`docker compose logs kafka` |
| `nginx` 502/504 | api 未 healthy 或端口不匹配 | `docker compose ps api`；`curl -v http://api:8080/activity/list`（compose 网络内） |
| 所有秒杀 503 `code=5000` | Redis 故障或熔断打开 | 看 `seckill_circuit_open`、`docker compose logs api \| grep -i redis`、`redis-cli PING`；见 RUNBOOK |
| 秒杀 409/4006 但库存看起来还有 | 售罄标记或 `sold` 残留 / 活动结束 / 库存被回滚 | 查 `/admin/activities/{id}/stats`；`redis-cli GET seckill:stock:{id}`、`HGETALL seckill:meta:{id}` |
| 成功预占但一直 `QUEUING` | Relay/Kafka/消费者链路 | 看 `seckill_relay_stream_length`、worker 日志、Kafka consumer group lag；见 RUNBOOK |
| 一致性告警 `seckill_consistency_mismatches > 0` | 有取消回滚失败或数据异常 | 看 worker 日志 `Consistency violation: activity ...` 与活动 id；等待对账补偿或按 RUNBOOK 处理 |
| 端口 80 被占用 | `ss -ltnp \| grep :80` | 修改 `.env` 的 `HTTP_PORT` 后 `docker compose up -d nginx` |
| 首次构建慢/失败 | 网络无法访问 Maven Central / Docker Hub | 配置镜像加速或代理；重试 `docker compose build --no-cache api worker` |

更多告警处置步骤见 [RUNBOOK.md](RUNBOOK.md)。
