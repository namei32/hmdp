local voucherId = ARGV[1]
local userId = ARGV[2]
local orderId = ARGV[3]
local pendingTtlSeconds = tonumber(ARGV[4])
local nowMillis = ARGV[5]

local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingKey = KEYS[3]
local metaKey = KEYS[4]

local beginTime = redis.call('hget', metaKey, 'beginTime')
local endTime = redis.call('hget', metaKey, 'endTime')
local stock = redis.call('get', stockKey)
if (not beginTime or not endTime or not stock) then
    return 3
end

local now = tonumber(nowMillis)
if (now < tonumber(beginTime)) then
    return 4
end
if (now > tonumber(endTime)) then
    return 5
end

if (tonumber(stock) <= 0) then
    return 1
end

if (redis.call('sismember', orderKey, userId) == 1) then
    return 2
end

redis.call('incrby', stockKey, -1)
redis.call('sadd', orderKey, userId)
redis.call('hset', pendingKey,
        'orderId', orderId,
        'userId', userId,
        'voucherId', voucherId,
        'status', 'PENDING',
        'createTime', nowMillis,
        'updateTime', nowMillis)
redis.call('expire', pendingKey, pendingTtlSeconds)

return 0
