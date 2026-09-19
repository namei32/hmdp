-- Apply an authoritative full snapshot, never a +/- event. Delayed events cannot regress it.
-- Compare decimal versions as strings so BIGINT versions do not lose precision in Lua.
if redis.call('TYPE', KEYS[1]).ok ~= 'hash' then redis.call('DEL', KEYS[1]) end
local old = redis.call('HGET', KEYS[1], 'version')
local version = ARGV[1]
if old and (#old > #version or (#old == #version and old > version)) then return 0 end
redis.call('HSET', KEYS[1], 'version', version, 'stock', ARGV[2],
    'beginTime', ARGV[3], 'endTime', ARGV[4])
redis.call('EXPIRE', KEYS[1], ARGV[5])
return 1
