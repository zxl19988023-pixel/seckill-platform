-- Idempotently release a previously deducted reservation back to the stock pool.
--
-- KEYS[1] stock key, KEYS[2] sold set, KEYS[3] empty key, KEYS[4] released marker set,
-- KEYS[5] meta hash
-- ARGV[1] idempotency token (e.g. "order:123" for cancellation, "event:<uuid>" for dead event)
-- ARGV[2] buyer id
-- ARGV[3] "1" to remove buyer from sold set (dead event, buyer may retry), "0" to keep
--           the buyer in sold set (order canceled: one order per user per activity)
-- ARGV[4] expireAt epoch millis
--
-- Returns: 1 released, 0 already processed, -1 runtime state missing (expired/flushed)

if redis.call('EXISTS', KEYS[5]) == 0 then
    return -1
end
if redis.call('SADD', KEYS[4], ARGV[1]) == 0 then
    return 0
end
redis.call('PEXPIREAT', KEYS[4], ARGV[4])
redis.call('INCR', KEYS[1])
redis.call('PEXPIREAT', KEYS[1], ARGV[4])
if ARGV[3] == '1' then
    redis.call('SREM', KEYS[2], ARGV[2])
end
redis.call('DEL', KEYS[3])
return 1
