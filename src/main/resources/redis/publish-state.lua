local operation, user, request, reservedAt = ARGV[1], ARGV[2], ARGV[3], tonumber(ARGV[4])
local item = request .. ':' .. user
if tonumber(redis.call('ZSCORE', KEYS[3], item)) ~= reservedAt
    or redis.call('SISMEMBER', KEYS[2], user) ~= 1 then
    return 0
end
local raw = redis.call('GET', KEYS[1])
if not raw then
    return 0
end
local ok, state = pcall(cjson.decode, raw)
if not ok or type(state) ~= 'table' or state.status ~= 'PENDING'
    or state.requestId ~= request or state.reservedAtMs ~= reservedAt then
    return 0
end
if operation == 'inspect' then
    return 1
end
if state.publishConfirmed then
    return 0
end
if state.publishClosed then
    return operation == 'close' and 1 or 0
end

if operation == 'confirm' then
    state.publishConfirmed = true
else
    local time = redis.call('TIME')
    local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    local window, interval, maxAttempts = tonumber(ARGV[5]), tonumber(ARGV[6]), tonumber(ARGV[7])
    local last = state.lastPublishAtMs or 0
    local attempts = state.publishAttempts or 0
    if now - last < interval then
        return 0
    end
    if operation == 'close' then
        -- 与确认回调竞争时只允许一方改变投递状态，真正取消仍由 MySQL 裁决。
        if now - reservedAt < window then
            return 0
        end
        state.publishClosed = true
    elseif operation == 'begin' then
        if now - reservedAt >= window or attempts >= maxAttempts then
            return 0
        end
        state.publishAttempts = attempts + 1
        state.lastPublishAtMs = now
    else
        return 0
    end
end
redis.call('SET', KEYS[1], cjson.encode(state))
return operation == 'begin' and state.publishAttempts or 1
