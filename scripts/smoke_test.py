#!/usr/bin/env python3
"""End-to-end smoke test against a running stack (through Nginx or the API directly).

Usage:
    python3 scripts/smoke_test.py [--base-url http://localhost:80]

The script reads ADMIN_USERNAME / ADMIN_PASSWORD / HTTP_PORT from the environment or from the
repository .env file. It creates a throwaway goods + activity, registers two fresh users, runs
two purchases (one paid, one canceled), checks duplicate protection and stock invariants, and
then ends the activity. Exits non-zero on the first failed assertion.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ROOT_DIR = Path(__file__).resolve().parent.parent


def load_dotenv() -> None:
    env_file = ROOT_DIR / ".env"
    if not env_file.exists():
        return
    for raw_line in env_file.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        if key and key not in os.environ:
            os.environ[key] = value.strip()


class ApiError(AssertionError):
    pass


def request(base_url: str, method: str, path: str, body: Any = None, token: str | None = None,
            timeout: float = 10.0) -> tuple[int, Any, dict[str, str]]:
    url = base_url.rstrip("/") + path
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            payload = json.loads(raw) if raw.strip() else None
            return resp.status, payload, dict(resp.headers)
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            payload = json.loads(raw) if raw else None
        except json.JSONDecodeError:
            payload = raw
        return err.code, payload, dict(err.headers)
    except urllib.error.URLError as err:
        raise ApiError(f"{method} {url} failed: {err}") from err


def expect(condition: bool, message: str) -> None:
    if not condition:
        raise ApiError(message)


def ok(label: str, detail: str = "") -> None:
    print(f"[ OK ] {label}" + (f" - {detail}" if detail else ""))


def wait_ready(base_url: str, attempts: int = 45) -> None:
    last_error = ""
    for _ in range(attempts):
        try:
            status, payload, _ = request(base_url, "GET", "/activity/list")
            if status == 200 and isinstance(payload, dict) and payload.get("code") == 200:
                return
            last_error = f"status={status} body={payload}"
        except ApiError as err:
            last_error = str(err)
        time.sleep(2)
    raise ApiError(f"API did not become ready via {base_url}: {last_error}")


def login(base_url: str, username: str, password: str) -> str:
    status, payload, _ = request(base_url, "POST", "/user/login",
                                 {"username": username, "password": password})
    expect(status == 200 and payload and payload.get("code") == 200,
           f"login failed for {username}: status={status} body={payload}")
    return payload["data"]["token"]


def poll_order(base_url: str, token: str, activity_id: int, timeout_seconds: float = 20.0) -> dict:
    deadline = time.time() + timeout_seconds
    last_state = None
    while time.time() < deadline:
        status, payload, _ = request(base_url, "GET", f"/seckill/result/{activity_id}", token=token)
        if status == 200 and payload and payload.get("code") == 200:
            data = payload["data"]
            last_state = data.get("state")
            if last_state == "ORDER_CREATED" and data.get("order"):
                return data["order"]
        time.sleep(0.2)
    raise ApiError(f"order was not created within {timeout_seconds}s, last state={last_state}")


def main() -> int:
    load_dotenv()
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default=os.environ.get("BASE_URL") or
                        f"http://localhost:{os.environ.get('HTTP_PORT', '80')}")
    args = parser.parse_args()
    base_url = args.base_url.rstrip("/")

    admin_username = os.environ.get("ADMIN_USERNAME", "admin")
    admin_password = os.environ.get("ADMIN_PASSWORD", "")
    if not admin_password:
        print("ADMIN_PASSWORD is not set (check .env).", file=sys.stderr)
        return 2

    print(f"Smoke test against {base_url}")
    wait_ready(base_url)
    ok("API ready")

    # 1. Authentication and authorization boundaries --------------------------------
    status, payload, _ = request(base_url, "GET", "/seckill/path/1")
    expect(status == 401 and payload and payload.get("code") == 4010,
           f"unauthenticated seckill path must be 401/4010, got {status} {payload}")
    ok("unauthenticated request rejected", "HTTP 401 / code 4010")

    admin_token = login(base_url, admin_username, admin_password)
    ok("admin login")
    status, payload, _ = request(base_url, "GET", "/user/info", token=admin_token)
    expect(status == 200 and payload["data"]["role"] == "ADMIN", f"admin info unexpected: {payload}")

    # 2. Admin creates goods + activity and preheats --------------------------------
    ts = int(time.time() * 1000)
    status, payload, _ = request(base_url, "POST", "/admin/goods", {
        "goodsName": f"Smoke Test Goods {ts}",
        "goodsTitle": "端到端冒烟测试商品",
        "goodsImg": "",
        "goodsPrice": 199.00,
        "goodsDetail": "Created by scripts/smoke_test.py",
    }, token=admin_token)
    expect(status == 200 and payload["code"] == 200, f"create goods failed: {status} {payload}")
    goods_id = payload["data"]["id"]
    ok("goods created", f"goodsId={goods_id}")

    # The API stores local date-times in Asia/Shanghai (UTC+8, no DST).
    shanghai_offset = 8 * 3600
    now_ms = int(time.time() * 1000)

    def shanghai_iso(epoch_ms: int) -> str:
        t = time.gmtime((epoch_ms + shanghai_offset * 1000) // 1000)
        return time.strftime("%Y-%m-%dT%H:%M:%S", t)

    status, payload, _ = request(base_url, "POST", "/admin/activities", {
        "goodsId": goods_id,
        "seckillPrice": 9.90,
        "stockCount": 3,
        "startTime": shanghai_iso(now_ms - 60_000),
        "endTime": shanghai_iso(now_ms + 30 * 60_000),
    }, token=admin_token)
    expect(status == 200 and payload["code"] == 200, f"create activity failed: {status} {payload}")
    activity_id = payload["data"]["id"]
    ok("activity created", f"activityId={activity_id} stock=3")

    status, payload, _ = request(base_url, "POST", f"/admin/activities/{activity_id}/preheat",
                                 token=admin_token)
    expect(status == 200 and payload["data"]["ready"] is True, f"preheat failed: {status} {payload}")
    ok("activity preheated", f"phase={payload['data']['phase']}")

    # 3. Two fresh users -------------------------------------------------------------
    suffix = str(ts)[-9:]
    user_password = "SmokeTest123!"
    tokens = []
    for idx in (1, 2):
        username = f"smoke_{suffix}_{idx}"
        status, payload, _ = request(base_url, "POST", "/user/register", {
            "username": username, "password": user_password, "nickname": f"Smoke {idx}",
        })
        expect(status == 200 and payload["code"] == 200, f"register failed: {status} {payload}")
        tokens.append(login(base_url, username, user_password))
    user1_token, user2_token = tokens
    ok("two users registered and logged in")

    # A normal user must not reach admin APIs.
    status, payload, _ = request(base_url, "GET", f"/admin/activities/{activity_id}/stats",
                                 token=user1_token)
    expect(status == 403 and payload and payload.get("code") == 4011,
           f"non-admin access to /admin must be 403/4011, got {status} {payload}")
    ok("non-admin rejected from admin API", "HTTP 403 / code 4011")

    # 4. User 1: path -> execute -> poll -> pay ----------------------------------------
    status, payload, _ = request(base_url, "GET", f"/seckill/path/{activity_id}", token=user1_token)
    expect(status == 200 and payload["code"] == 200, f"get path failed: {status} {payload}")
    path1 = payload["data"]["path"]
    status, payload, _ = request(base_url, "POST", f"/seckill/{path1}/execute",
                                 {"activityId": activity_id}, token=user1_token)
    expect(status == 200 and payload["code"] == 200, f"user1 execute failed: {status} {payload}")
    event1 = payload["data"]["eventId"]
    ok("user1 reserved", f"eventId={event1}")
    order1 = poll_order(base_url, user1_token, activity_id)
    expect(order1["status"] == 0, f"new order must be unpaid: {order1}")
    status, payload, _ = request(base_url, "POST", f"/order/pay/{order1['id']}", token=user1_token)
    expect(status == 200 and payload["data"]["status"] == 1, f"pay failed: {status} {payload}")
    ok("user1 order paid", f"orderId={order1['id']}")

    # Replaying the consumed path is rejected; a fresh path yields duplicate-purchase.
    status, payload, _ = request(base_url, "POST", f"/seckill/{path1}/execute",
                                 {"activityId": activity_id}, token=user1_token)
    expect(status == 403 and payload["code"] == 4003, f"path replay must fail 403/4003: {status} {payload}")
    ok("one-time path replay rejected", "HTTP 403 / code 4003")

    status, payload, _ = request(base_url, "GET", f"/seckill/path/{activity_id}", token=user1_token)
    path1b = payload["data"]["path"]
    status, payload, _ = request(base_url, "POST", f"/seckill/{path1b}/execute",
                                 {"activityId": activity_id}, token=user1_token)
    expect(status == 409 and payload["code"] == 4007, f"duplicate must fail 409/4007: {status} {payload}")
    ok("duplicate purchase rejected", "HTTP 409 / code 4007")

    # 5. User 2: path -> execute -> poll -> cancel ---------------------------------------
    status, payload, _ = request(base_url, "GET", f"/seckill/path/{activity_id}", token=user2_token)
    path2 = payload["data"]["path"]
    status, payload, _ = request(base_url, "POST", f"/seckill/{path2}/execute",
                                 {"activityId": activity_id}, token=user2_token)
    expect(status == 200 and payload["code"] == 200, f"user2 execute failed: {status} {payload}")
    order2 = poll_order(base_url, user2_token, activity_id)
    status, payload, _ = request(base_url, "POST", f"/order/cancel/{order2['id']}", token=user2_token)
    expect(status == 200 and payload["data"]["status"] == 2, f"cancel failed: {status} {payload}")
    ok("user2 order canceled", f"orderId={order2['id']}")

    # Canceled buyer cannot buy again in the same activity.
    status, payload, _ = request(base_url, "GET", f"/seckill/path/{activity_id}", token=user2_token)
    path2b = payload["data"]["path"]
    status, payload, _ = request(base_url, "POST", f"/seckill/{path2b}/execute",
                                 {"activityId": activity_id}, token=user2_token)
    expect(status == 409 and payload["code"] == 4007,
           f"canceled buyer re-buy must fail 409/4007: {status} {payload}")
    ok("canceled buyer blocked from re-buying", "HTTP 409 / code 4007")

    # 6. Stock / order invariants -------------------------------------------------------
    # Small wait so any asynchronous stock release/order visibility is settled.
    time.sleep(0.5)
    status, payload, _ = request(base_url, "GET", f"/admin/activities/{activity_id}/stats",
                                 token=admin_token)
    expect(status == 200 and payload["code"] == 200, f"stats failed: {status} {payload}")
    stats = payload["data"]
    expect(stats["initialStock"] == 3, f"initialStock mismatch: {stats}")
    expect(stats["remainingStock"] == 2, f"remainingStock must be 2 after one cancel: {stats}")
    expect(stats["paidOrders"] == 1, f"paidOrders must be 1: {stats}")
    expect(stats["canceledOrders"] == 1, f"canceledOrders must be 1: {stats}")
    expect(stats["activeOrders"] == 1, f"activeOrders must be 1: {stats}")
    expect(stats["consistent"] is True, f"stats inconsistent: {stats}")
    ok("stock and order invariants consistent",
       f"remaining={stats['remainingStock']} paid={stats['paidOrders']} canceled={stats['canceledOrders']}")

    # 7. End the activity so it disappears from the hot window ----------------------------
    status, payload, _ = request(base_url, "POST", f"/admin/activities/{activity_id}/end",
                                 token=admin_token)
    expect(status == 200 and payload["data"]["phase"] == "ENDED", f"end failed: {status} {payload}")
    status, payload, _ = request(base_url, "GET", f"/seckill/path/{activity_id}", token=user1_token)
    expect(status == 409 and payload["code"] == 4005, f"ended activity must reject with 4005: {status} {payload}")
    ok("activity ended", f"activityId={activity_id}")

    print("\nSmoke test PASSED")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ApiError as exc:
        print(f"\nSmoke test FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(130)
