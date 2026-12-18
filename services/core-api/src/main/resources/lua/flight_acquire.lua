-- atomically acquire the singleflight leader lock or join the followers set
-- KEYS[1] = leader key, KEYS[2] = followers set key
-- ARGV[1] = member id, ARGV[2] = ttl milliseconds
local ttlMs = tonumber(ARGV[2])
if ttlMs == nil or ttlMs < 1 then
  ttlMs = 1000
end
if redis.call('SETNX', KEYS[1], ARGV[1]) == 1 then
  redis.call('PEXPIRE', KEYS[1], ttlMs)
  return 1
end
redis.call('SADD', KEYS[2], ARGV[1])
redis.call('PEXPIRE', KEYS[2], ttlMs)
return 0
