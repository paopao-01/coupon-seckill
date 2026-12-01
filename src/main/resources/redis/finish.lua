-- 只有 MySQL 已提交终态，且本次请求依然持有预扣，才允许改变 Redis 库存。
local user, request, finalId, status, reason = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5]
if redis.call('TYPE', KEYS[4]).ok ~= 'string' then
    return 0
end
local ok, current = pcall(cjson.decode, redis.call('GET', KEYS[4]))
if not ok or type(current) ~= 'table' then
    return 0
end
if current.status == status and current.requestId == finalId then
    return 1
end
if current.status ~= 'PENDING' or current.requestId ~= request then
    return 0
end

local item = request .. ':' .. user
if redis.call('TYPE', KEYS[1]).ok ~= 'hash' or redis.call('HGET', KEYS[1], 'ready') ~= '1'
    or redis.call('TYPE', KEYS[2]).ok ~= 'string' or redis.call('TYPE', KEYS[3]).ok ~= 'set'
    or redis.call('TYPE', KEYS[5]).ok ~= 'zset'
    or redis.call('SISMEMBER', KEYS[3], user) ~= 1 or not redis.call('ZSCORE', KEYS[5], item) then
    return 0
end

local result = {requestId=finalId, status=status}
local refund = status == 'FAILED' or finalId ~= request
if status == 'FAILED' then
    result.failureReason = reason
end
local encoded = cjson.encode(result)
if refund then
    local stock = redis.call('GET', KEYS[2])
    if (stock ~= '0' and not string.match(stock, '^[1-9]%d*$')) or tonumber(stock) >= 2147483647 then
        return 0
    end
end
-- 先移除待确认标记，避免后续命令异常中断时，重试再次返还同一张券。
redis.call('ZREM', KEYS[5], item)
if refund then
    redis.call('INCR', KEYS[2])
    if status == 'FAILED' then
        redis.call('SREM', KEYS[3], user)
    end
end
redis.call('SET', KEYS[4], encoded)
return 1
