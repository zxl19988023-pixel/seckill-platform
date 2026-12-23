-- Atomic hot path: validate one-time path, enforce per-user rate limit, verify sale window,
-- reject duplicates / sold out, decrement stock, record buyer and enqueue order event.
--
-- KEYS[1] path key      (string, bound to activity + user)
-- KEYS[2] stock key     (string integer)
-- KEYS[3] sold set      (set of user ids)
-- KEYS[4] empty key     (string "1", sold-out fast path)
-- KEYS[5] limit key     (string counter)
-- KEYS[6] stream key    (Redis Stream order-event outbox)
-- KEYS[7] meta hash     (startAt / endAt / expireAt in epoch millis)
--
-- ARGV[1] userId
-- ARGV[2] path token
-- ARGV[3] per-user limit (count)
-- ARGV[4] rate-limit window (millis)
-- ARGV[5] order event JSON
--
-- Returns: 1 ok, 0 sold out, -1 duplicate, -2 invalid path, -3 rate limited,
--          -4 not started, -5 ended, -6 not ready

local path = redis.call('GET', KEYS[1])
if not path or path ~= ARGV[2] then
    return -2
end
-- One-time use: any request that passes path validation consumes it.
redis.call('DEL', KEYS[1])

local current = redis.call('INCR', KEYS[5])
if current == 1 then
    redis.call('PEXPIRE', KEYS[5], ARGV[4])
else
    local ttl = redis.call('PTTL', KEYS[5])
    if ttl < 0 then
        redis.call('PEXPIRE', KEYS[5], ARGV[4])
    end
end
if current > tonumber(ARGV[3]) then
    return -3
end

if redis.call('EXISTS', KEYS[7]) == 0 then
    return -6
end
local startAt = tonumber(redis.call('HGET', KEYS[7], 'startAt'))
local endAt = tonumber(redis.call('HGET', KEYS[7], 'endAt'))
if not startAt or not endAt then
    return -6
end

local tm = redis.call('TIME')
local now = tonumber(tm[1]) * 1000 + math.floor(tonumber(tm[2]) / 1000)
if now < startAt then
    return -4
end
if now >= endAt then
    return -5
end

if redis.call('SISMEMBER', KEYS[3], ARGV[1]) == 1 then
    return -1
end
if redis.call('EXISTS', KEYS[4]) == 1 then
    return 0
end

local stock = tonumber(redis.call('GET', KEYS[2]) or '0')
if stock <= 0 then
    redis.call('SET', KEYS[4], '1')
    local expireAt = tonumber(redis.call('HGET', KEYS[7], 'expireAt') or '0')
    if expireAt > 0 then
        redis.call('PEXPIREAT', KEYS[4], expireAt)
    end
    return 0
end

redis.call('DECR', KEYS[2])
redis.call('SADD', KEYS[3], ARGV[1])
local expireAt = tonumber(redis.call('HGET', KEYS[7], 'expireAt') or '0')
if expireAt > 0 then
    redis.call('PEXPIREAT', KEYS[3], expireAt)
end
-- Reservation and order-creation intent are persisted atomically in Redis; a relay
-- process forwards the event to Kafka. This closes the "stock deducted but event lost"
-- failure window that exists when Redis and a broker are updated separately.
redis.call('XADD', KEYS[6], '*', 'event', ARGV[5])
return 1
