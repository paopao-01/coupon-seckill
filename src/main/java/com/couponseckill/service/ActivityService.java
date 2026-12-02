package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.CreateActivityRequest;
import com.couponseckill.entity.CouponActivity;
import com.couponseckill.entity.CouponStock;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponActivityMapper.ActivitySummary;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.vo.ActivityView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

@Service
public class ActivityService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ActivityService.class);
    private final CouponActivityMapper activityMapper;
    private final CouponStockMapper stockMapper;
    private final CouponRedisStore redis;
    private final TransactionTemplate transactions;

    public ActivityService(CouponActivityMapper activityMapper, CouponStockMapper stockMapper,
                           CouponRedisStore redis, PlatformTransactionManager transactionManager) {
        this.activityMapper = activityMapper;
        this.stockMapper = stockMapper;
        this.redis = redis;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 活动与库存一并提交，随后预热 Redis。预热未确认时保留活动 ID 并返回 ready=false。
     */
    public ActivityView create(CreateActivityRequest request) {
        ActivityView activity = transactions.execute(status -> insertActivity(request));
        boolean ready;
        try {
            ready = redis.warmUp(activity);
        } catch (DataAccessException exception) {
            LOGGER.warn("Activity warm-up unavailable, activityId={}", activity.activityId());
            ready = false;
        }
        return new ActivityView(activity.activityId(), activity.name(), activity.totalStock(), activity.startTime(),
                activity.endTime(), activity.status(), ready);
    }

    public List<ActivityView> list(int limit) {
        // 在同一 UTC 毫秒时间点筛选未结束活动、计算活动状态。
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        List<ActivitySummary> activities = activityMapper.findUnended(now, limit);
        Set<Long> ready;
        try {
            ready = redis.readyActivityIds(activities.stream().map(ActivitySummary::id).toList());
        } catch (DataAccessException exception) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "活动就绪状态暂时不可用");
        }
        return activities.stream()
                .map(activity -> new ActivityView(Long.toString(activity.id()), activity.name(), activity.totalStock(),
                        activity.startTime().toInstant(ZoneOffset.UTC), activity.endTime().toInstant(ZoneOffset.UTC),
                        now.isBefore(activity.startTime()) ? "NOT_STARTED" : "ACTIVE", ready.contains(activity.id())))
                .toList();
    }

    private ActivityView insertActivity(CreateActivityRequest request) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDateTime start = parseUtc(request.startTime());
        LocalDateTime end = parseUtc(request.endTime());
        LocalDateTime createdAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (!end.isAfter(start) || !end.isAfter(createdAt)) {
            throw invalidTime("结束时间必须晚于开始时间且尚未结束");
        }

        CouponActivity activity = new CouponActivity(request.name(), request.totalStock(), start, end, createdAt);
        if (activityMapper.insert(activity) != 1 || activity.getId() == null) {
            throw new IllegalStateException("Activity insert did not return an ID");
        }
        if (stockMapper.insert(new CouponStock(activity.getId(), request.totalStock())) != 1) {
            throw new IllegalStateException("Initial stock insert did not affect one row");
        }

        String status = createdAt.isBefore(start) ? "NOT_STARTED" : "ACTIVE";
        return new ActivityView(activity.getId().toString(), request.name(), request.totalStock(),
                start.toInstant(ZoneOffset.UTC), end.toInstant(ZoneOffset.UTC), status, false);
    }

    private LocalDateTime parseUtc(String value) {
        try {
            // MySQL 的 DATETIME(3) 按 UTC 存储，先转换时区，再丢弃偏移量。
            LocalDateTime utc = OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (utc.getYear() < 1000 || utc.getYear() > 9999) {
                throw invalidTime("UTC 时间超出支持范围");
            }
            return utc;
        } catch (DateTimeParseException exception) {
            throw invalidTime("活动时间必须为带时区的有效 ISO 8601 时间");
        }
    }

    private ApiException invalidTime(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", message);
    }
}
