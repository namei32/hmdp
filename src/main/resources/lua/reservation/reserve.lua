-- KEYS: metadata, stock, user holders, reservation, send index, resolution index.
-- All keys use the voucher hash tag. Validate before the first write.
local expected={'hash','string','hash','hash','zset','zset'}
for i,k in ipairs(KEYS) do
  local t=redis.call('TYPE',k).ok
  if t~='none' and t~=expected[i] then return {'CORRUPT',''} end
end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[1] or redis.call('HGET',KEYS[1],'state')~='READY' then return {'UNAVAILABLE',''} end
if redis.call('EXISTS',KEYS[4])==1 then return {'EXISTING',redis.call('HGET',KEYS[4],'admittedAt')} end
local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
local stock=tonumber(redis.call('GET',KEYS[2]))
local begin=tonumber(redis.call('HGET',KEYS[1],'begin')); local finish=tonumber(redis.call('HGET',KEYS[1],'end'))
if not stock or stock<0 or not begin or not finish then return {'CORRUPT',''} end
local total=tonumber(redis.call('HGET',KEYS[1],'total'))
if not total or stock+redis.call('HLEN',KEYS[3])~=total then return {'CORRUPT',''} end
if now<begin then return {'NOT_STARTED',''} end
if now>=finish then return {'ENDED',''} end
if redis.call('HEXISTS',KEYS[3],ARGV[2])==1 then return {'DUPLICATE',''} end
if stock<=0 then return {'SOLD_OUT',''} end
redis.call('DECR',KEYS[2])
redis.call('HSET',KEYS[3],ARGV[2],ARGV[3])
redis.call('HSET',KEYS[4],'epoch',ARGV[1],'user',ARGV[2],'request',ARGV[3],
 'admittedAt',now,'status','RESERVED','sendStatus','PENDING','orderId','','version','0')
redis.call('ZADD',KEYS[5],now,ARGV[4])
redis.call('ZADD',KEYS[6],now+tonumber(ARGV[5]),ARGV[4])
return {'RESERVED',tostring(now)}
