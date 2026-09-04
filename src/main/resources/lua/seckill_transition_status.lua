local pendingKey = KEYS[1]

local orderId = ARGV[1]
local targetStatus = ARGV[2]
local reason = ARGV[3]
local pendingTtlSeconds = tonumber(ARGV[4])
local nowMillis = ARGV[5]

if (redis.call('exists', pendingKey) == 0) then
    return -1
end

if (redis.call('hget', pendingKey, 'orderId') ~= orderId) then
    return -2
end

local currentStatus = redis.call('hget', pendingKey, 'status')
if (currentStatus == targetStatus) then
    return 0
end

local allowed = false
for index = 6, #ARGV do
    if (currentStatus == ARGV[index]) then
        allowed = true
        break
    end
end

if (not allowed) then
    return -3
end

if (reason == '') then
    redis.call('hdel', pendingKey, 'reason')
    redis.call('hset', pendingKey, 'status', targetStatus, 'updateTime', nowMillis)
else
    redis.call('hset', pendingKey,
            'status', targetStatus,
            'reason', reason,
            'updateTime', nowMillis)
end
redis.call('expire', pendingKey, pendingTtlSeconds)

return 1
