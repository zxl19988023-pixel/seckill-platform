-- Force an activity to be ended immediately (manual admin stop).
-- KEYS[1] meta hash; ARGV[1] new endAt epoch millis (use 0 to end immediately)
-- Returns 1 if runtime state existed and was updated, 0 otherwise.

if redis.call('EXISTS', KEYS[1]) == 0 then
    return 0
end
redis.call('HSET', KEYS[1], 'endAt', ARGV[1])
return 1
