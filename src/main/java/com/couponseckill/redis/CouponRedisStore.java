package com.couponseckill.redis;

import com.couponseckill.mapper.UserCouponMapper.ClaimedUser;
import com.couponseckill.vo.ActivityView;
import com.couponseckill.vo.CouponGrabView;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
public class CouponRedisStore {

    private static final DefaultRedisScript<Long> WARM_UP = script("warm-up", Long.class);
    private static final DefaultRedisScript<String> RESERVE = script("reserve", String.class);
    private static final DefaultRedisScript<Long> FINISH = script("finish", Long.class);
    private static final DefaultRedisScript<Long> GRAB_RATE = script("grab-rate", Long.class);
    private static final DefaultRedisScript<Long> PUBLISH_STATE = script("publish-state", Long.class);
    private static final DefaultRedisScript<String> STOCK_MAINTENANCE = script("stock-maintenance", String.class);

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
        return decodeResult(redis.opsForValue().get(resultKey(tag(activityId), userId)));
    }

    private StoredResult decodeResult(String value) {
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

    public long beginPublish(PendingClaim claim, long publishWindowMs, long intervalMs, int maxAttempts) {
        return publishState(claim, "begin", publishWindowMs, intervalMs, maxAttempts);
    }

    public void confirmPublish(PendingClaim claim) {
        publishState(claim, "confirm", 0, 0, 0);
    }

    public boolean closePublish(PendingClaim claim, long publishWindowMs, long confirmTimeoutMs) {
        return publishState(claim, "close", publishWindowMs, confirmTimeoutMs, 0) == 1;
    }

    public boolean ownsPending(PendingClaim claim) {
        return publishState(claim, "inspect", 0, 0, 0) == 1;
    }

    public List<PendingClaim> pendingPage(long activityId, long cutoffMs, long offset, int limit) {
        var tuples = redis.opsForZSet().rangeByScoreWithScores("coupon:pending:" + tag(activityId),
                0, cutoffMs, offset, limit);
        if (tuples == null) {
            throw new DataRetrievalFailureException("Redis pending scan returned no result");
        }
        List<PendingClaim> pending = new ArrayList<>(tuples.size());
        for (var tuple : tuples) {
            try {
                String member = tuple.getValue();
                String requestId = member.substring(0, 36);
                String user = member.substring(37);
                double score = tuple.getScore();
                if (member.charAt(36) != ':' || !UUID.fromString(requestId).toString().equals(requestId)
                        || !user.matches("[1-9][0-9]{0,18}") || score <= 0 || score != (long) score) {
                    throw new IllegalArgumentException("Invalid pending claim");
                }
                pending.add(new PendingClaim(activityId, Long.parseLong(user), requestId, (long) score));
            } catch (IllegalArgumentException | IndexOutOfBoundsException exception) {
                throw new DataRetrievalFailureException("Invalid Redis pending claim for activity " + activityId, exception);
            }
        }
        return pending;
    }

    public PendingCounts countOwned(long activityId, List<PendingClaim> claims, long overdueBeforeMs) {
        if (claims.isEmpty()) {
            return new PendingCounts(0, 0);
        }
        String tag = tag(activityId);
        var responses = redis.executePipelined((RedisCallback<Object>) connection -> {
            var commands = (StringRedisConnection) connection;
            for (PendingClaim claim : claims) {
                commands.get(resultKey(tag, claim.userId()));
                commands.sIsMember("coupon:users:" + tag, Long.toString(claim.userId()));
            }
            return null;
        });
        long owned = 0;
        long overdue = 0;
        for (int index = 0; index < claims.size(); index++) {
            PendingClaim claim = claims.get(index);
            StoredResult result = decodeResult((String) responses.get(index * 2));
            if (Boolean.TRUE.equals(responses.get(index * 2 + 1)) && result != null
                    && "PENDING".equals(result.status()) && claim.requestId().equals(result.requestId())
                    && result.reservedAtMs() == claim.reservedAtMs()) {
                owned++;
                if (result.publishConfirmed() && claim.reservedAtMs() <= overdueBeforeMs) {
                    overdue++;
                }
            }
        }
        return new PendingCounts(owned, overdue);
    }

    public StockCache stockSnapshot(long activityId) {
        String[] parts = stockMaintenance(activityId, "view").split("\\|");
        return new StockCache("-".equals(parts[0]) ? null : Integer.valueOf(parts[0]),
                "-".equals(parts[1]) ? null : Long.valueOf(parts[1]), parts[2]);
    }

    public boolean closeForRebuild(long activityId, long startAtMs, long endAtMs) {
        return "1".equals(stockMaintenance(activityId, "close", Long.toString(startAtMs), Long.toString(endAtMs)));
    }

    public boolean resetStock(long activityId, int remaining, int batchSize) {
        if (!"1".equals(stockMaintenance(activityId, "reset", Integer.toString(remaining)))) {
            return false;
        }
        String pattern = "coupon:result:" + tag(activityId) + ":*";
        try (var cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(batchSize).build())) {
            List<String> keys = new ArrayList<>(batchSize);
            while (cursor.hasNext()) {
                keys.add(cursor.next());
                if (keys.size() == batchSize) {
                    redis.unlink(keys);
                    keys.clear();
                }
            }
            if (!keys.isEmpty()) {
                redis.unlink(keys);
            }
        }
        return true;
    }

    public void restoreClaims(long activityId, List<ClaimedUser> claims) {
        String tag = tag(activityId);
        redis.executePipelined((RedisCallback<Object>) connection -> {
            var commands = (StringRedisConnection) connection;
            for (ClaimedUser claim : claims) {
                commands.sAdd("coupon:users:" + tag, Long.toString(claim.userId()));
                commands.set(resultKey(tag, claim.userId()), encodeSuccess(claim.requestId()));
            }
            return null;
        });
    }

    public boolean openAfterRebuild(long activityId, int remaining, long claimed) {
        return "1".equals(stockMaintenance(activityId, "open", Integer.toString(remaining), Long.toString(claimed)));
    }

    private String encodeSuccess(String requestId) {
        try {
            return json.writeValueAsString(new CouponGrabView(requestId, "SUCCESS"));
        } catch (JsonProcessingException exception) {
            throw new DataRetrievalFailureException("Cannot encode rebuilt claim result", exception);
        }
    }

    private String stockMaintenance(long activityId, String operation, String... values) {
        String tag = tag(activityId);
        String[] arguments = new String[values.length + 1];
        arguments[0] = operation;
        System.arraycopy(values, 0, arguments, 1, values.length);
        String result = redis.execute(STOCK_MAINTENANCE,
                List.of("coupon:activity:" + tag, "coupon:stock:" + tag, "coupon:pending:" + tag, "coupon:users:" + tag),
                (Object[]) arguments);
        if (result == null) {
            throw new DataRetrievalFailureException("Redis stock maintenance returned no result");
        }
        return result;
    }

    private long publishState(PendingClaim claim, String operation, long windowMs, long intervalMs, int maxAttempts) {
        String tag = tag(claim.activityId());
        Long result = redis.execute(PUBLISH_STATE,
                List.of(resultKey(tag, claim.userId()), "coupon:users:" + tag, "coupon:pending:" + tag),
                operation, Long.toString(claim.userId()), claim.requestId(), Long.toString(claim.reservedAtMs()),
                Long.toString(windowMs), Long.toString(intervalMs), Integer.toString(maxAttempts));
        if (result == null) {
            throw new DataRetrievalFailureException("Redis publish state returned no result");
        }
        return result;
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

    public record PendingClaim(long activityId, long userId, String requestId, long reservedAtMs) {
    }

    public record PendingCounts(long owned, long overdueConfirmed) {
    }

    public record StockCache(Integer remaining, Long pendingEntries, String gate) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record StoredResult(String requestId, String status, String failureReason, long reservedAtMs,
                                boolean publishConfirmed) {
    }
}
