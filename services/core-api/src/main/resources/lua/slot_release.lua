-- release one concurrency slot
-- KEYS[1] = slot key
local key = KEYS[1]
local current = tonumber(redis.call('GET', key) or '0')
if current <= 0 then
  redis.call('DEL', key)
  return 0
end
local value = redis.call('DECR', key)
if value <= 0 then
  redis.call('DEL', key)
end
return value
