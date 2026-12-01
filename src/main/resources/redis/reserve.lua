-- KEYS 按活动、库存、用户集合、用户结果、待确认集合排序，均属于同一活动。
if redis.call('TYPE', KEYS[1]).ok ~= 'hash' or redis.call('TYPE', KEYS[2]).ok ~= 'string' then
    return 'NOT_READY'
end
local activity = redis.call('HMGET', KEYS[1], 'ready', 'startAtMs', 'endAtMs')
local startAt, endAt = tonumber(activity[2]), tonumber(activity[3])
local stockText = redis.call('GET', KEYS[2])
if activity[1] ~= '1' or not startAt or not endAt or startAt >= endAt
    or (stockText ~= '0' and not string.match(stockText, '^[1-9]%d*$'))
    or tonumber(stockText) > 2147483647 then
    return 'NOT_READY'
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if now < startAt then
    return 'NOT_STARTED'
end
if now >= endAt then
    return 'ENDED'
end

local usersType = redis.call('TYPE', KEYS[3]).ok
local resultType = redis.call('TYPE', KEYS[4]).ok
local pendingType = redis.call('TYPE', KEYS[5]).ok
if (usersType ~= 'none' and usersType ~= 'set') or (resultType ~= 'none' and resultType ~= 'string')
    or (pendingType ~= 'none' and pendingType ~= 'zset') then
    return 'INCONSISTENT'
end

local user, request = ARGV[1], ARGV[2]
local hasUser = redis.call('SISMEMBER', KEYS[3], user) == 1
local raw = redis.call('GET', KEYS[4])
if raw then
    local ok, result = pcall(cjson.decode, raw)
    if not ok or type(result) ~= 'table' or type(result.requestId) ~= 'string' then
        return 'INCONSISTENT'
    end
    if hasUser and result.status == 'SUCCESS' then
        return 'ALREADY_CLAIMED|' .. result.requestId
    end
    if hasUser and result.status == 'PENDING'
        and redis.call('ZSCORE', KEYS[5], result.requestId .. ':' .. user) then
        return 'PENDING|' .. result.requestId
    end
    if hasUser or result.status ~= 'FAILED' then
        return 'INCONSISTENT'
    end
elseif hasUser then
    return 'INCONSISTENT'
end

if tonumber(stockText) == 0 then
    return 'SOLD_OUT'
end
local pending = cjson.encode({requestId=request, status='PENDING', reservedAtMs=now, publishConfirmed=false})
redis.call('DECR', KEYS[2])
redis.call('SADD', KEYS[3], user)
redis.call('SET', KEYS[4], pending)
redis.call('ZADD', KEYS[5], now, request .. ':' .. user)
return 'RESERVED|' .. string.format('%.0f', now)
