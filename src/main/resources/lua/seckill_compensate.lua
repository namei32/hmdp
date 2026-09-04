local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingKey = KEYS[3]

local userId = ARGV[1]
local voucherId = ARGV[2]
local orderId = ARGV[3]
local reason = ARGV[4]
local pendingTtlSeconds = tonumber(ARGV[5])
local nowMillis = ARGV[6] or ''
local keepPurchaseMarker = ARGV[7] == '1'

if (redis.call('exists', pendingKey) == 0) then
    return -1
end

if (redis.call('hget', pendingKey, 'orderId') ~= orderId
        or redis.call('hget', pendingKey, 'userId') ~= userId
        or redis.call('hget', pendingKey, 'voucherId') ~= voucherId) then
    return -2
end

local status = redis.call('hget', pendingKey, 'status')
if (status == 'FAILED') then
    return 0
end
if (status == 'PERSISTED') then
    return 2
end
if (status ~= 'PENDING' and status ~= 'SENT') then
    return -3
end

if (redis.call('exists', stockKey) == 0) then
    return -4
end

if (redis.call('sismember', orderKey, userId) == 1) then
    redis.call('incrby', stockKey, 1)
    if (not keepPurchaseMarker) then
        redis.call('srem', orderKey, userId)
    end
elseif (keepPurchaseMarker) then
    redis.call('sadd', orderKey, userId)
end

redis.call('hset', pendingKey, 'status', 'FAILED', 'reason', reason, 'updateTime', nowMillis)
redis.call('expire', pendingKey, pendingTtlSeconds)

return 1
