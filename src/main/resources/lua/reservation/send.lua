-- mode claim/ack. Lease token fences callbacks from an earlier sender.
local expected={'hash','hash','zset'}
for i,k in ipairs(KEYS) do
 local t=redis.call('TYPE',k).ok
 if t~='none' and t~=expected[i] then return 0 end
end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[1] or redis.call('HGET',KEYS[1],'state')~='READY' then return 0 end
if redis.call('HGET',KEYS[2],'status')~='RESERVED' then redis.call('ZREM',KEYS[3],ARGV[2]); return 0 end
local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
if ARGV[3]=='claim' then
 local score=tonumber(redis.call('ZSCORE',KEYS[3],ARGV[2]))
 if not score or score>now then return 0 end
 redis.call('HSET',KEYS[2],'sendStatus','SENDING','sendToken',ARGV[4])
 redis.call('ZADD',KEYS[3],now+tonumber(ARGV[5]),ARGV[2]); return 1
end
if redis.call('HGET',KEYS[2],'sendToken')~=ARGV[4] then return 0 end
redis.call('HSET',KEYS[2],'sendStatus','SENT')
redis.call('ZREM',KEYS[3],ARGV[2]); return 1
