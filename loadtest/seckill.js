// k6 hot-path load test for the seckill platform.
//
// Flow per iteration (one unique synthetic user per iteration):
//   GET  /seckill/path/{activityId}      -> one-time user-bound path token
//   POST /seckill/{path}/execute         -> atomic Redis Lua reservation
//   on success: poll /seckill/result/{activityId} until the order is created, then pay with
//               probability PAY_RATE (simulates realistic post-win behavior)
//
// Tokens are signed locally with JWT_SECRET (same HS256 claims as the API) so the test does not
// need to register/login thousands of users; JWT auth is stateless and the seckill path never
// reads the user table.
//
// Environment:
//   BASE_URL       target, default http://api:8080 (direct) - can be http://nginx to test the edge
//   JWT_SECRET     required, must match the API's JWT_SECRET
//   JWT_ISSUER     default seckill-platform
//   ADMIN_USERNAME / ADMIN_PASSWORD  used only in setup/teardown
//   RATE           arrival rate (iterations/second), default 2000
//   DURATION       default 30s
//   PRE_VUS        default 500, MAX_VUS default 2000
//   STOCK          activity stock created in setup, default 1000
//   PAY_RATE       fraction of winners that pay immediately, default 0.8

import http from 'k6/http';
import { check, sleep } from 'k6';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://api:8080').replace(/\/+$/, '');
const JWT_SECRET = __ENV.JWT_SECRET || '';
const JWT_ISSUER = __ENV.JWT_ISSUER || 'seckill-platform';
const ADMIN_USERNAME = __ENV.ADMIN_USERNAME || 'admin';
const ADMIN_PASSWORD = __ENV.ADMIN_PASSWORD || '';
const RATE = parseInt(__ENV.RATE || '2000', 10);
const DURATION = __ENV.DURATION || '30s';
const PRE_VUS = parseInt(__ENV.PRE_VUS || '500', 10);
const MAX_VUS = parseInt(__ENV.MAX_VUS || '2000', 10);
const STOCK = parseInt(__ENV.STOCK || '1000', 10);
const PAY_RATE = parseFloat(__ENV.PAY_RATE || '0.8');
const USER_ID_BASE = 1000000;

const successTotal = new Counter('seckill_success_total');
const rejectedTotal = new Counter('seckill_rejected_total');
const executeDuration = new Trend('seckill_execute_duration', true);
const orderCreated = new Counter('seckill_order_created_total');
const orderTimeout = new Counter('seckill_order_timeout_total');
const pathFailure = new Counter('seckill_path_failed_total');
const orderWait = new Trend('order_create_wait_ms', true);

export const options = {
  scenarios: {
    hot_path: {
      executor: 'constant-arrival-rate',
      exec: 'hotPath',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: PRE_VUS,
      maxVUs: MAX_VUS,
      gracefulStop: '60s',
    },
  },
  thresholds: {
    // 4xx business rejections (sold out, duplicate, rate limited) are expected statuses.
    // This threshold only fails on 5xx / network errors / unexpected statuses.
    http_req_failed: ['rate<0.01'],
    seckill_execute_duration: ['p(95)<300', 'p(99)<800'],
    order_create_wait_ms: ['p(95)<5000'],
    checks: ['rate>0.99'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
};

function b64url(input) {
  return encoding.b64encode(input)
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/g, '');
}

function signUserToken(userId) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'HS256', typ: 'JWT' };
  const payload = {
    iss: JWT_ISSUER,
    sub: String(userId),
    username: 'lt' + userId,
    role: 'USER',
    iat: now,
    exp: now + 7200,
  };
  const signingInput = b64url(JSON.stringify(header)) + '.' + b64url(JSON.stringify(payload));
  const signature = crypto.createHmac('sha256', JWT_SECRET)
    .update(signingInput)
    .digest('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/g, '');
  return signingInput + '.' + signature;
}

// Formats epoch millis as an Asia/Shanghai (UTC+8, no DST) local ISO date-time.
function shanghaiIso(epochMs) {
  const d = new Date(epochMs + 8 * 3600 * 1000);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getUTCFullYear()}-${p(d.getUTCMonth() + 1)}-${p(d.getUTCDate())}` +
    `T${p(d.getUTCHours())}:${p(d.getUTCMinutes())}:${p(d.getUTCSeconds())}`;
}

function adminLogin() {
  const res = http.post(`${BASE_URL}/user/login`,
    JSON.stringify({ username: ADMIN_USERNAME, password: ADMIN_PASSWORD }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'POST /user/login' } });
  if (res.status !== 200) {
    throw new Error(`admin login failed: status=${res.status} body=${res.body}`);
  }
  return res.json().data.token;
}

function postAdminJson(path, payload, token, tag) {
  const res = http.post(`${BASE_URL}${path}`, JSON.stringify(payload), {
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token },
    tags: { name: tag },
  });
  if (res.status !== 200) {
    throw new Error(`${tag} failed: status=${res.status} body=${res.body}`);
  }
  return res.json().data;
}

export function setup() {
  if (!JWT_SECRET) {
    throw new Error('JWT_SECRET environment variable is required');
  }
  const adminToken = adminLogin();
  const nowMs = Date.now();
  const goods = postAdminJson('/admin/goods', {
    goodsName: 'k6-loadtest-' + nowMs,
    goodsTitle: 'k6 hot-path load test item',
    goodsImg: '',
    goodsPrice: 199.0,
    goodsDetail: 'created by loadtest/seckill.js',
  }, adminToken, 'SETUP POST /admin/goods');

  const activity = postAdminJson('/admin/activities', {
    goodsId: goods.id,
    seckillPrice: 9.9,
    stockCount: STOCK,
    startTime: shanghaiIso(nowMs - 60 * 1000),
    endTime: shanghaiIso(nowMs + 4 * 3600 * 1000),
  }, adminToken, 'SETUP POST /admin/activities');

  const preheated = postAdminJson(`/admin/activities/${activity.id}/preheat`, {},
    adminToken, 'SETUP POST /admin/activities/preheat');
  if (!preheated.ready) {
    throw new Error('activity preheat did not become ready: ' + JSON.stringify(preheated));
  }
  console.log(`[setup] activityId=${activity.id} stock=${STOCK} window=${activity.startTime}..${activity.endTime}`);
  return { activityId: activity.id };
}

export function teardown(data) {
  try {
    const adminToken = adminLogin();
    const headers = { Authorization: 'Bearer ' + adminToken };
    const stats = http.get(`${BASE_URL}/admin/activities/${data.activityId}/stats`,
      { headers, tags: { name: 'TEARDOWN GET /admin/stats' } });
    console.log('[teardown] stats: ' + stats.body);
    const ended = http.post(`${BASE_URL}/admin/activities/${data.activityId}/end`, null,
      { headers, tags: { name: 'TEARDOWN POST /admin/end' } });
    console.log(`[teardown] end activity status=${ended.status}`);
  } catch (e) {
    console.warn('[teardown] failed: ' + e);
  }
}

function waitForOrder(activityId, headers) {
  const startedAt = Date.now();
  for (let i = 0; i < 40; i++) {
    const res = http.get(`${BASE_URL}/seckill/result/${activityId}`, {
      headers,
      tags: { name: 'GET /seckill/result' },
      responseCallback: http.expectedStatuses(200),
    });
    if (res.status === 200) {
      let body = null;
      try {
        body = res.json();
      } catch (e) {
        body = null;
      }
      if (body && body.data && body.data.state === 'ORDER_CREATED' && body.data.order) {
        orderWait.add(Date.now() - startedAt);
        return body.data.order;
      }
    }
    sleep(0.1);
  }
  return null;
}

export function hotPath(data) {
  const activityId = data.activityId;
  // Globally unique synthetic user per iteration -> every request is a fresh buyer.
  const userId = USER_ID_BASE + exec.scenario.iterationInTest;
  const authHeaders = { Authorization: 'Bearer ' + signUserToken(userId) };

  const pathRes = http.get(`${BASE_URL}/seckill/path/${activityId}`, {
    headers: authHeaders,
    tags: { name: 'GET /seckill/path' },
    responseCallback: http.expectedStatuses(200),
  });
  check(pathRes, { 'path token issued': (r) => r.status === 200 });
  if (pathRes.status !== 200) {
    pathFailure.add(1);
    return;
  }
  let path = null;
  try {
    path = pathRes.json().data.path;
  } catch (e) {
    path = null;
  }
  if (!path) {
    pathFailure.add(1);
    return;
  }

  const startedAt = Date.now();
  const executeRes = http.post(`${BASE_URL}/seckill/${path}/execute`,
    JSON.stringify({ activityId: activityId }), {
      headers: {
        'Content-Type': 'application/json',
        Authorization: authHeaders.Authorization,
      },
      tags: { name: 'POST /seckill/execute' },
      // Business rejections are part of normal flash-sale behavior.
      responseCallback: http.expectedStatuses(200, 403, 409, 429),
    });
  executeDuration.add(Date.now() - startedAt);

  let body = null;
  try {
    body = executeRes.json();
  } catch (e) {
    body = null;
  }
  const code = body ? body.code : null;

  if (executeRes.status === 200 && code === 200) {
    successTotal.add(1);
    const order = waitForOrder(activityId, authHeaders);
    if (!order) {
      orderTimeout.add(1);
      return;
    }
    orderCreated.add(1);
    if (Math.random() < PAY_RATE) {
      const payRes = http.post(`${BASE_URL}/order/pay/${order.id}`, null, {
        headers: authHeaders,
        tags: { name: 'POST /order/pay' },
        responseCallback: http.expectedStatuses(200),
      });
      check(payRes, { 'order paid': (r) => r.status === 200 });
    }
    return;
  }

  if (executeRes.status >= 500) {
    rejectedTotal.add(1, { reason: 'http_' + executeRes.status });
    check(executeRes, { 'execute not 5xx': (r) => r.status < 500 });
    return;
  }
  rejectedTotal.add(1, { reason: code ? String(code) : 'http_' + executeRes.status });
  check(executeRes, { 'execute business rejection': (r) => r.status === 200 || (body && body.success === false) });
}
