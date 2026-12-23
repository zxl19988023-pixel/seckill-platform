# API 文档

- Base URL：`http://<host>:${HTTP_PORT}`（经 Nginx）或内部 `http://api:8080`
- 请求/响应：`application/json; charset=utf-8`
- 时间格式：ISO 本地时间 `yyyy-MM-ddTHH:mm:ss`（`Asia/Shanghai`，无时区偏移）
- 认证：`Authorization: Bearer <JWT>`（HS256，默认有效期 2 小时）
- 追踪：请求头 `X-Request-Id`（可选，8-64 位字母数字/下划线/连字符）；响应头回传 `X-Request-Id`，Nginx 对不合规/缺失的值自动生成

## 1. 通用响应信封

成功：

```json
{
  "code": 200,
  "message": "成功",
  "data": { },
  "timestamp": 1798000000000,
  "success": true
}
```

失败（`data` 为 `null`）：

```json
{
  "code": 4006,
  "message": "商品已售罄",
  "data": null,
  "timestamp": 1798000000000,
  "success": false
}
```

> 例外：Nginx 边缘限流返回 `429 {"code":4008,"message":"请求过于频繁，请稍后再试","data":null,"success":false}`（无 `timestamp`）；Nginx 上游不可用返回 `503 {"code":5000,"message":"系统繁忙，请稍后重试","data":null,"success":false}`。

## 2. 错误码

| code | HTTP | 含义 | 典型场景 |
|---|---|---|---|
| 200 | 200 | 成功 | |
| 4001 | 401 | 用户名或密码错误 | 登录失败 |
| 4002 | 401 | Token 无效或已过期 | JWT 校验失败（过滤器层） |
| 4003 | 403 | 非法秒杀地址 | path 不存在/不匹配/已使用 |
| 4004 | 409 | 活动未开始 | `now < startAt` |
| 4005 | 409 | 活动已结束 | `now >= endAt` 或 `status=ENDED` |
| 4006 | 409 | 商品已售罄 | 库存为 0 |
| 4007 | 409 | 重复购买 | 用户已在 `sold` 集合 |
| 4008 | 429 | 请求过于频繁 | 用户级限流（Lua，5/s）或本地令牌桶 |
| 4009 | 202 | 排队中 | 保留错误码（当前 execute 成功返回 200 + state=QUEUING） |
| 4010 | 401 | 未登录或登录已过期 | 缺失/无效 Authorization |
| 4011 | 403 | 无权访问 | 普通用户访问 `/admin/**` |
| 4012 | 409 | 用户名已存在 | 注册重名 |
| 4013 | 403 | 用户已被禁用 | `status=0` |
| 4020 | 404 | 商品不存在 | 创建活动/查询商品 |
| 4021 | 404 | 活动不存在 | 活动 id 不存在 |
| 4022 | 409 | 活动未预热，暂不可秒杀 | DRAFT 活动被秒杀 / Redis 运行态缺失 |
| 4024 | 409 | 活动当前状态不允许该操作 | 非预期状态迁移 |
| 4030 | 404 | 订单不存在 | |
| 4031 | 403 | 无权操作该订单 | 操作他人订单 |
| 4032 | 409 | 订单状态不允许该操作 | 已支付订单取消、已取消订单支付、状态竞争 |
| 4040 | 400 | 请求参数不合法 | Bean Validation / JSON 解析失败 |
| 4041 | 405 | 请求方法不支持 | |
| 4042 | 404 | 接口不存在 | |
| 5000 | 503 | 系统繁忙，请稍后重试 | Redis 熔断/异常、预热/结束失败、状态更新冲突 |
| 5001 | 500 | 系统内部错误 | 未捕获异常 |

## 3. 认证

### POST /user/register

公开。请求：

```json
{"username": "alice001", "password": "Passw0rd!23", "nickname": "Alice"}
```

- `username`：`^[a-zA-Z0-9_]{3,32}$`
- `password`：8-72 位
- `nickname`：可选，≤64

响应 `data`：`{"id": 7, "username": "alice001", "nickname": "Alice", "role": "USER"}`

### POST /user/login

公开。请求：

```json
{"username": "alice001", "password": "Passw0rd!23"}
```

响应 `data`：

```json
{
  "token": "eyJhbGciOiJIUzI1NiJ9...",
  "tokenType": "Bearer",
  "expiresInSeconds": 7200,
  "user": {"id": 7, "username": "alice001", "nickname": "Alice", "role": "USER"}
}
```

### GET /user/info

需登录。响应 `data` 同 `UserVO`。

## 4. 商品（公开）

| 接口 | 说明 |
|---|---|
| `GET /goods/list` | 商品列表（`GoodsVO[]`） |
| `GET /goods/{id}` | 商品详情 |

`GoodsVO`：`{id, goodsName, goodsTitle, goodsImg, goodsPrice, goodsDetail, createTime}`。

## 5. 活动（公开读）

| 接口 | 说明 |
|---|---|
| `GET /activity/list` | 活动列表（本地缓存 2s） |
| `GET /activity/{id}` | 活动详情 |

`ActivityVO`：

```json
{
  "id": 1,
  "goodsId": 1,
  "goodsName": "Demo Phone",
  "goodsTitle": "限时秒杀",
  "goodsImg": "",
  "goodsPrice": 1999.00,
  "seckillPrice": 999.00,
  "stockCount": 10,
  "startTime": "2026-12-23T10:00:00",
  "endTime": "2026-12-23T12:00:00",
  "status": 1,
  "phase": "ONGOING",
  "ready": true
}
```

- `status`：`0=DRAFT`、`1=PREHEATED`、`2=ENDED`
- `phase`：`DRAFT` / `UPCOMING`（已预热未到开始时间）/ `ONGOING` / `ENDED`（DB 已结束或到达 `endTime`）
- `ready`：`status == 1`

## 6. 秒杀（需登录）

### GET /seckill/path/{activityId}

校验活动存在、未结束、已预热、已到开始时间，生成一次性且绑定当前用户的随机 token（默认 TTL 30s）。

响应 `data`：

```json
{"activityId": 1, "path": "Xr3k...32urlsafe", "expiresInSeconds": 30, "serverTime": "2026-12-23T11:00:00"}
```

错误：`4005` 已结束、`4022` 未预热/运行态缺失、`4004` 未开始、`4021` 不存在、`5000` 生成失败（Redis 异常）。

### POST /seckill/{path}/execute

请求体：`{"activityId": 1}`。**path 一次性**：一旦通过校验即被消费，即使后续因限流/窗口/重复/售罄被拒绝，再次使用同一 path 会得到 `403/4003`。

成功（HTTP 200）：

```json
{"code": 200, "message": "成功", "data": {"eventId": "9f1c...", "state": "QUEUING", "activityId": 1}, "timestamp": 1798000000000, "success": true}
```

业务拒绝（HTTP 4xx，`success=false`）：

| 情况 | HTTP | code |
|---|---|---|
| 非法/已用 path | 403 | 4003 |
| 用户级限流（5 次/秒）或实例本地限流 | 429 | 4008 |
| 活动未开始 | 409 | 4004 |
| 活动已结束 | 409 | 4005 |
| 已售罄 | 409 | 4006 |
| 重复购买（含取消后再次购买） | 409 | 4007 |
| 活动未就绪/运行态缺失 | 409 | 4022 |
| Redis 熔断/内部异常 | 503 | 5000 |

说明：

- 成功仅代表**已原子预占库存并入队订单事件**，订单由 worker 异步创建，需轮询 `/seckill/result/{activityId}`。
- 同一用户同一活动只能成功一次；取消/超时关单不会恢复购买资格（库存会回补给别人）；只有事件最终进入 DLT 并被补偿回滚后，用户才重新获得资格。

### GET /seckill/result/{activityId}

响应 `data`：

```json
{"state": "ORDER_CREATED", "order": { "id": 1, "orderNo": "…", "userId": 7, "activityId": 1, "amount": 999.00, "status": 0, "createTime": "…", "payTime": null, "updateTime": "…" }}
```

- `ORDER_CREATED`：订单已创建（`order` 非空）
- `QUEUING`：当前用户在该活动的 `sold` 集合中但订单尚未落库（`order=null`）
- `NOT_RESERVED`：未预占且无订单（可用新 path 重新秒杀，或被 DLT 回滚后重试）

## 7. 订单（需登录）

| 接口 | 权限 | 说明 |
|---|---|---|
| `GET /order/{orderId}` | 本人或 ADMIN | 查询订单（`OrderVO`） |
| `POST /order/pay/{orderId}` | 本人 | 模拟支付：`UNPAID→PAID`，已支付幂等返回当前订单；已取消返回 `409/4032` |
| `POST /order/cancel/{orderId}` | 本人 | 取消未支付订单：`UNPAID→CANCELED` 并幂等回补 Redis 库存；已取消幂等返回；已支付返回 `409/4032` |

`OrderVO`：`{id, orderNo, userId, activityId, amount, status, createTime, payTime, updateTime}`，`status`：`0=未支付`、`1=已支付`、`2=已取消`。

并发语义：支付与取消/超时任务同时发生时，条件 SQL 更新保证只有一个成功，另一个得到 `409/4032`（或按其已读状态重新返回结果）。取消/超时后的库存回补是幂等的；若 Redis 暂时失败，对账任务会在后台重试补偿。

## 8. 管理接口（ADMIN）

需要角色 `ADMIN` 的 JWT；普通用户访问返回 `403/4011`。

### POST /admin/goods

```json
{"goodsName": "Demo Phone", "goodsTitle": "限时秒杀", "goodsImg": "", "goodsPrice": 1999.00, "goodsDetail": "..."}
```

- `goodsName` 必填 ≤128；`goodsTitle` ≤256；`goodsImg` ≤512；`goodsPrice` ≥0.01 且最多 2 位小数；`goodsDetail` ≤20000。
- 响应 `data`：`GoodsVO`。

### POST /admin/activities

```json
{"goodsId": 1, "seckillPrice": 999.00, "stockCount": 10, "startTime": "2026-12-23T10:00:00", "endTime": "2026-12-23T12:00:00"}
```

- `goodsId` 必填且商品存在；`seckillPrice` ≥0.01；`stockCount` 1–10,000,000；`startTime < endTime` 且 `endTime > now`。
- 新活动状态 `DRAFT`。响应 `data`：`ActivityVO`。

### POST /admin/activities/{id}/preheat

- 幂等：DRAFT → PREHEATED 并初始化 Redis；已预热且运行态存在直接返回；已结束返回 `4005`。
- 若 DB 已 PREHEATED 但 Redis 运行态缺失返回 `503/5000`（需人工核对）；Redis 初始化异常会回退 DB 为 DRAFT 并返回 `503/5000` 可重试。
- 响应 `data`：`ActivityVO`（`ready=true`）。

### POST /admin/activities/preheat-pending

预热所有未结束的 DRAFT 活动。响应 `data`：成功数量（整数）。

### POST /admin/activities/{id}/end

- 先设置 Redis `endAt=0` 立即停售，再更新 DB 状态为 `ENDED`；两步幂等，第二步失败返回 `503/5000` 可重试。
- 响应 `data`：`ActivityVO`（`phase="ENDED"`, `status=2`）。

### GET /admin/activities/{id}/stats

响应 `data`：

```json
{
  "activityId": 1,
  "initialStock": 10,
  "remainingStock": 8,
  "soldSetSize": 2,
  "unpaidOrders": 0,
  "paidOrders": 1,
  "canceledOrders": 1,
  "activeOrders": 1,
  "totalOrders": 2,
  "consistent": true,
  "phase": "ONGOING",
  "startTime": "2026-12-23T10:00:00",
  "endTime": "2026-12-23T12:00:00"
}
```

`consistent`：运行态存在时为 `remainingStock + activeOrders == initialStock`；运行态不存在时为 `status == DRAFT` 或 `phase == ENDED`。

## 9. Actuator（仅内部网络）

- `GET /actuator/health`、`/actuator/health/liveness`、`/actuator/health/readiness`
- `GET /actuator/prometheus`、`/actuator/metrics/**`、`/actuator/info`
- 经 Nginx 公网入口访问 `/actuator/**` 一律返回 404。API 与 worker 端口在 compose 中不映射到宿主机。

## 10. curl 快速示例

```bash
BASE=http://localhost
# 登录
TOKEN=$(curl -s -X POST $BASE/user/login -H 'Content-Type: application/json' \
  -d '{"username":"alice001","password":"Passw0rd!23"}' | jq -r .data.token)

# 获取 path → 执行
PATH=$(curl -s $BASE/seckill/path/1 -H "Authorization: Bearer $TOKEN" | jq -r .data.path)
curl -s -X POST "$BASE/seckill/$PATH/execute" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"activityId":1}' | jq

# 轮询结果
curl -s $BASE/seckill/result/1 -H "Authorization: Bearer $TOKEN" | jq

# 支付 / 取消
curl -s -X POST $BASE/order/pay/123 -H "Authorization: Bearer $TOKEN" | jq
curl -s -X POST $BASE/order/cancel/123 -H "Authorization: Bearer $TOKEN" | jq

# 管理端
curl -s -X POST $BASE/admin/activities/1/preheat -H "Authorization: Bearer $ADMIN_TOKEN" | jq
curl -s $BASE/admin/activities/1/stats -H "Authorization: Bearer $ADMIN_TOKEN" | jq
```
