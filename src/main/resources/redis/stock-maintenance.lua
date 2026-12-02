local operation = ARGV[1]
local activityType = redis.call('TYPE', KEYS[1]).ok
local pendingType = redis.call('TYPE', KEYS[3]).ok
local gate = activityType == 'hash' and redis.call('HGET', KEYS[1], 'ready') or '-'
local pending = pendingType == 'zset' and redis.call('ZCARD', KEYS[3]) or (pendingType == 'none' and 0 or '-')

if operation == 'view' then
    local stock = redis.call('TYPE', KEYS[2]).ok == 'string' and redis.call('GET', KEYS[2]) or '-'
    if stock ~= '0' and (not string.match(stock, '^[1-9]%d*$') or tonumber(stock) > 2147483647) then
        stock = '-'
    end
    return stock .. '|' .. pending .. '|' .. (gate == '0' and 'closed' or (gate == '1' and 'open' or 'unknown'))
end
if pending ~= 0 or (activityType ~= 'hash' and activityType ~= 'none') then
    return '0'
end
if operation == 'close' then
    -- 与 reserve.lua 原子互斥。只有当前没有预扣时才能关闭并进入重建准备。
    redis.call('HSET', KEYS[1], 'ready', '0', 'startAtMs', ARGV[2], 'endAtMs', ARGV[3])
    return '1'
end
if gate ~= '0' then
    return '0'
end
if operation == 'reset' then
    -- 保持关闸直到 MySQL 领取记录已完整回填并复核。
    redis.call('DEL', KEYS[4])
    redis.call('SET', KEYS[2], ARGV[2])
    return '1'
end
if operation == 'open' and redis.call('GET', KEYS[2]) == ARGV[2]
    and redis.call('SCARD', KEYS[4]) == tonumber(ARGV[3]) then
    redis.call('HSET', KEYS[1], 'ready', '1')
    return '1'
end
return '0'
