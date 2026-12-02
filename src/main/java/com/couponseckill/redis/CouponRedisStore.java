package com.couponseckill.redis;

import com.couponseckill.vo.ActivityView;
import com.couponseckill.vo.CouponGrabView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class CouponRedisStore {

    private static final DefaultRedisScript<Long> WARM_UP = script("warm-up", Long.class);
    private static final DefaultRedisScript<String> RESERVE = script("reserve", String.class);
    private static final DefaultRedisScript<Long> FINISH = script("finish", Long.class);
    private static final DefaultRedisScript<Long> GRAB_RATE = script("grab-rate", Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public CouponRedisStore(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public boolean warmUp(ActivityView activity) {
        String tag = tag(Long.parseLong(activity.activityId()));
        Long ready = redis.execute(WARM_UP, List.of("coupon:activity:" + tag, "coupon:stock:" + tag),
                Long.toString(activity.startTime().toEpochMilli()), Long.toString(activity.endTime().toEpochMilli()),
                Integer.toString(activity.totalStock()));
        return Long.valueOf(1).equals(ready);
    }

    public boolean tryAcquireGrab(long userId, int maxRequests, long windowMs) {
        Long allowed = redis.execute(GRAB_RATE, List.of("coupon:rate:" + tag(userId)),
                Integer.toString(maxRequests), Long.toString(windowMs));
        if (allowed == null) {
            throw new DataRetrievalFailureException("Redis grab rate check returned no result");
        }
        return allowed == 1;
    }

    public Reservation reserve(long activityId, long userId, String requestId) {
        String result = redis.execute(RESERVE, claimKeys(activityId, userId), Long.toString(userId), requestId);
        if (result == null) {
            throw new DataRetrievalFailureException("Redis reservation returned no result");
        }
        int separator = result.indexOf('|');
        if (result.startsWith("RESERVED|")) {
            try {
                return new Reservation("RESERVED", requestId, Long.parseLong(result.substring(separator + 1)));
            } catch (NumberFormatException exception) {
                throw new DataRetrievalFailureException("Invalid Redis reservation timestamp", exception);
            }
        }
        return separator < 0 ? new Reservation(result, requestId, 0)
                : new Reservation(result.substring(0, separator), result.substring(separator + 1), 0);
    }

    public CouponGrabView result(long activityId, long userId) {
        StoredResult stored = readResult(activityId, userId);
        return stored == null ? null : new CouponGrabView(stored.requestId(), stored.status(), stored.failureReason());
    }

    /** Redis 响应丢失时，只恢复本次调用实际持有的预扣及原始时间。 */
    public Reservation recoverReservation(long activityId, long userId, String requestId) {
        StoredResult stored = readResult(activityId, userId);
        if (stored != null && requestId.equals(stored.requestId()) && "PENDING".equals(stored.status())
                && stored.reservedAtMs() > 0) {
            return new Reservation("RESERVED", requestId, stored.reservedAtMs());
        }
        return null;
    }

    private StoredResult readResult(long activityId, long userId) {
        String value = redis.opsForValue().get(resultKey(tag(activityId), userId));
        if (value == null) {
            return null;
        }
        try {
            StoredResult result = json.readValue(value, StoredResult.class);
            if (result == null || result.requestId() == null || result.status() == null) {
                throw new DataRetrievalFailureException("Incomplete coupon result in Redis");
            }
            return result;
        } catch (JsonProcessingException exception) {
            throw new DataRetrievalFailureException("Invalid coupon result in Redis", exception);
        }
    }

    public boolean isReady(long activityId) {
        String tag = tag(activityId);
        return "1".equals(redis.opsForHash().get("coupon:activity:" + tag, "ready"))
                && Boolean.TRUE.equals(redis.hasKey("coupon:stock:" + tag));
    }

    public Set<Long> readyActivityIds(List<Long> activityIds) {
        if (activityIds.isEmpty()) {
            return Set.of();
        }
        // 批量读取使用与 isReady 相同的判定，避免为列表逐个等待 Redis 往返。
        List<Object> replies = redis.executePipelined((RedisCallback<Object>) connection -> {
            StringRedisConnection commands = (StringRedisConnection) connection;
            for (long activityId : activityIds) {
                String tag = tag(activityId);
                commands.hGet("coupon:activity:" + tag, "ready");
                commands.exists("coupon:stock:" + tag);
            }
            return null;
        });
        Set<Long> ready = new HashSet<>();
        for (int index = 0; index < activityIds.size(); index++) {
            if ("1".equals(replies.get(index * 2)) && Boolean.TRUE.equals(replies.get(index * 2 + 1))) {
                ready.add(activityIds.get(index));
            }
        }
        return ready;
    }

    public boolean finish(long activityId, long userId, String reservationId, CouponGrabView outcome) {
        Long finished = redis.execute(FINISH, claimKeys(activityId, userId), Long.toString(userId), reservationId,
                outcome.requestId(), outcome.status(), outcome.failureReason() == null ? "" : outcome.failureReason());
        return Long.valueOf(1).equals(finished);
    }

    private static List<String> claimKeys(long activityId, long userId) {
        String tag = tag(activityId);
        return List.of("coupon:activity:" + tag, "coupon:stock:" + tag, "coupon:users:" + tag,
                resultKey(tag, userId), "coupon:pending:" + tag);
    }

    private static String resultKey(String tag, long userId) {
        return "coupon:result:" + tag + ":{" + userId + "}";
    }

    private static String tag(long activityId) {
        return "{" + activityId + "}";
    }

    private static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/" + name + ".lua"));
        script.setResultType(type);
        return script;
    }

    public record Reservation(String code, String requestId, long reservedAtMs) {
    }

    private record StoredResult(String requestId, String status, String failureReason, long reservedAtMs) {
    }
}
