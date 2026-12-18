-- acquire one concurrency slot
-- KEYS[1] = slot key, ARGV[1] = max slots, ARGV[2] = ttl seconds
local key = KEYS[1]
local maxSlots = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local current = tonumber(redis.call('GET', key) or '0')
if current >= maxSlots then
  return 0
end
redis.call('INCR', key)
redis.call('EXPIRE', key, ttl)
return 1
