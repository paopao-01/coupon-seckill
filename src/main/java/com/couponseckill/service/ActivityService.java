package com.couponseckill.service;

import com.couponseckill.common.ApiException;
import com.couponseckill.dto.CreateActivityRequest;
import com.couponseckill.entity.CouponActivity;
import com.couponseckill.entity.CouponStock;
import com.couponseckill.mapper.CouponActivityMapper;
import com.couponseckill.mapper.CouponStockMapper;
import com.couponseckill.vo.ActivityView;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

@Service
public class ActivityService {

    private final CouponActivityMapper activityMapper;
    private final CouponStockMapper stockMapper;

    public ActivityService(CouponActivityMapper activityMapper, CouponStockMapper stockMapper) {
        this.activityMapper = activityMapper;
        this.stockMapper = stockMapper;
    }

    /**
     * 创建活动并初始化库存。两张表在同一事务内写入，任一写入失败时整体回滚。
     */
    @Transactional
    public ActivityView create(CreateActivityRequest request) {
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
                start.toInstant(ZoneOffset.UTC), end.toInstant(ZoneOffset.UTC), status, true);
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
