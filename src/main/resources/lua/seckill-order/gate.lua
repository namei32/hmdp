-- A filter and rate limiter only. No stock or purchase qualification is reserved here.
-- Every key shares the voucher hash tag; order ids remain strings (not Lua doubles).
if redis.call('TYPE', KEYS[2]).ok == 'string' then
    local order = redis.call('GET', KEYS[2])
    if order and string.match(order, '^%d+$') then return {'PURCHASED', order} end
end
local now = redis.call('TIME')
local millis = now[1] * 1000 + math.floor(now[2] / 1000)
local decision = 'MISS'
if redis.call('TYPE', KEYS[1]).ok == 'hash' then
    local stock = tonumber(redis.call('HGET', KEYS[1], 'stock'))
    local beginTime = tonumber(redis.call('HGET', KEYS[1], 'beginTime'))
    local endTime = tonumber(redis.call('HGET', KEYS[1], 'endTime'))
    if stock and beginTime and endTime then
        if millis < beginTime then return {'NOT_STARTED', ''} end
        if millis >= endTime then return {'ENDED', ''} end
        if stock <= 0 then return {'SOLD_OUT', ''} end
        decision = 'ALLOW'
    end
end
if ARGV[1] == '1' then
    local capacity, rate = tonumber(ARGV[2]), tonumber(ARGV[3])
    local tokens, last = capacity, millis
    if redis.call('TYPE', KEYS[3]).ok == 'hash' then
        tokens = tonumber(redis.call('HGET', KEYS[3], 'tokens')) or capacity
        last = tonumber(redis.call('HGET', KEYS[3], 'last')) or millis
    else
        redis.call('DEL', KEYS[3])
    end
    tokens = math.min(capacity, tokens + math.max(0, millis - last) * rate / 1000)
    if tokens < 1 then return {'BUSY', ''} end
    redis.call('HSET', KEYS[3], 'tokens', tokens - 1, 'last', millis)
    redis.call('PEXPIRE', KEYS[3], math.ceil(capacity / rate * 1000) + 1000)
end
return {decision, ''}
