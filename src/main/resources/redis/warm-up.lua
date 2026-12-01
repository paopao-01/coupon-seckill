-- 已开放或部分初始化的活动不能用总库存覆盖正在使用的库存。
local activityType = redis.call('TYPE', KEYS[1]).ok
local stockType = redis.call('TYPE', KEYS[2]).ok
if activityType == 'hash' and stockType == 'string' then
    local activity = redis.call('HMGET', KEYS[1], 'ready', 'startAtMs', 'endAtMs')
    local stock = redis.call('GET', KEYS[2])
    if activity[1] == '1' and activity[2] == ARGV[1] and activity[3] == ARGV[2]
        and string.match(stock, '^%d+$') and tonumber(stock) <= tonumber(ARGV[3]) then
        return 1
    end
end
if activityType ~= 'none' or stockType ~= 'none' then
    return 0
end

redis.call('HSET', KEYS[1], 'startAtMs', ARGV[1], 'endAtMs', ARGV[2], 'ready', '0')
redis.call('SET', KEYS[2], ARGV[3])
redis.call('HSET', KEYS[1], 'ready', '1')
return 1
