local count = redis.call('GET', KEYS[1])
if not count then
    -- 首次请求同时设置计数和期限，之后的请求沿用这个窗口。
    redis.call('SET', KEYS[1], '1', 'PX', ARGV[2])
    return 1
end
if tonumber(count) >= tonumber(ARGV[1]) then
    return 0
end
redis.call('INCR', KEYS[1])
return 1
