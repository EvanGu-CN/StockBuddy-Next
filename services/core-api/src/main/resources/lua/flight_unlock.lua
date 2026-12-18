-- release a singleflight leader lock only when we still own it
-- KEYS[1] = leader key, ARGV[1] = member id
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
