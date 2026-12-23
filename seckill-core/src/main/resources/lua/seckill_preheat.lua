-- Initialize runtime state for a DRAFT activity. Caller guarantees this happens exactly once
-- per activity via the database status transition DRAFT -> PREHEATED.
--
-- KEYS[1] stock key, KEYS[2] sold set, KEYS[3] empty key, KEYS[4] meta hash
-- ARGV[1] initial stock, ARGV[2] startAt epoch millis, ARGV[3] endAt epoch millis,
-- ARGV[4] expireAt epoch millis
--
-- Returns: 1 initialized, 0 refused because live reservations already exist

-- Never reset runtime state that already contains successful buyers (protects against a
-- retried preheat after an ambiguous timeout followed by a sale).
if redis.call('EXISTS', KEYS[4]) == 1 and redis.call('SCARD', KEYS[2]) > 0 then
    return 0
end

redis.call('SET', KEYS[1], ARGV[1])
redis.call('DEL', KEYS[2], KEYS[3])
redis.call('HSET', KEYS[4], 'startAt', ARGV[2], 'endAt', ARGV[3], 'expireAt', ARGV[4])
redis.call('PEXPIREAT', KEYS[1], ARGV[4])
redis.call('PEXPIREAT', KEYS[4], ARGV[4])
return 1
