-- atomically release the singleflight leader lock and pop all waiting followers
-- KEYS[1] = leader key, KEYS[2] = followers set key
local members = redis.call('SMEMBERS', KEYS[2])
redis.call('DEL', KEYS[1])
redis.call('DEL', KEYS[2])
return members
