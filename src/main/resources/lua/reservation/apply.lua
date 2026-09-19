-- KEYS metadata,stock,users,reservation,send,resolve.
-- ARGV epoch,user,request,member,action,orderId,version.
local expected={'hash','string','hash','hash','zset','zset'}
for i,k in ipairs(KEYS) do
 local t=redis.call('TYPE',k).ok
 if t~='none' and t~=expected[i] then return -2 end
end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[1] or redis.call('HGET',KEYS[1],'state')~='READY' then return -1 end
if redis.call('EXISTS',KEYS[4])==0 then return -2 end
local state=redis.call('HGET',KEYS[4],'status')
local current=redis.call('HGET',KEYS[4],'orderId') or ''
if current~='' and ARGV[6]~='' and current~=ARGV[6] then return -2 end
if state=='RELEASED' then return 0 end
if state~='RESERVED' and state~='CONFIRMED' then return -2 end
local stock=tonumber(redis.call('GET',KEYS[2]))
local total=tonumber(redis.call('HGET',KEYS[1],'total'))
if not stock or stock<0 or not total or stock+redis.call('HLEN',KEYS[3])~=total then return -2 end
if redis.call('HGET',KEYS[3],ARGV[2])~=ARGV[3] then return -2 end
if tonumber(redis.call('HGET',KEYS[4],'version') or '0')>tonumber(ARGV[7]) then return 0 end
if ARGV[5]=='RELEASE' then
 if not tonumber(redis.call('GET',KEYS[2])) then return -2 end
 redis.call('INCR',KEYS[2])
 if redis.call('HGET',KEYS[3],ARGV[2])==ARGV[3] then redis.call('HDEL',KEYS[3],ARGV[2]) end
 redis.call('HSET',KEYS[4],'status','RELEASED')
else
 redis.call('HSET',KEYS[4],'status','CONFIRMED')
end
redis.call('HSET',KEYS[4],'orderId',ARGV[6],'version',ARGV[7])
redis.call('ZREM',KEYS[5],ARGV[4]); redis.call('ZREM',KEYS[6],ARGV[4])
return 1
