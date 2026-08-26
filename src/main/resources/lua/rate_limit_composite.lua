-- Atomically evaluate a token bucket and a sliding window.
--
-- A rejected request must not consume a token or add a sliding-window
-- member.  The previous Java implementation evaluated the two scripts one
-- after another, so a request rejected by the window still consumed a token.
local tokenKey = KEYS[1]
local windowKey = KEYS[2]

local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])
local window = tonumber(ARGV[5])
local threshold = tonumber(ARGV[6])
local member = ARGV[7]

-- Calculate the token-bucket state without consuming a token yet.
local data = redis.call('HMGET', tokenKey, 'tokens', 'last_time')
local tokens = tonumber(data[1])
local lastTime = tonumber(data[2])

if tokens == nil then
    tokens = capacity
    lastTime = now
end

local delta = math.max(0, now - lastTime)
local refill = delta * rate / 1000
local currentTokens = math.min(capacity, tokens + refill)
local tokenAllowed = currentTokens >= requested

-- Remove expired requests before checking the current window count.
redis.call('ZREMRANGEBYSCORE', windowKey, 0, now - window)
local currentWindow = redis.call('ZCARD', windowKey)
local windowAllowed = currentWindow < threshold

-- Persist the refreshed clock even when the request is rejected, but do not
-- consume a token or add a window member unless both controls allow it.
if not tokenAllowed or not windowAllowed then
    redis.call('HMSET', tokenKey, 'tokens', currentTokens, 'last_time', now)
    redis.call('EXPIRE', tokenKey, 3600)
    if currentWindow > 0 then
        redis.call('EXPIRE', windowKey, math.ceil(window / 1000) + 1)
    end
    return 0
end

redis.call('HMSET', tokenKey, 'tokens', currentTokens - requested, 'last_time', now)
redis.call('EXPIRE', tokenKey, 3600)
redis.call('ZADD', windowKey, now, member)
redis.call('EXPIRE', windowKey, math.ceil(window / 1000) + 1)
return 1
