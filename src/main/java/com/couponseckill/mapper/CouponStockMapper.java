package com.couponseckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.couponseckill.entity.CouponStock;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface CouponStockMapper extends BaseMapper<CouponStock> {

    @Select("SELECT remain_stock FROM coupon_stock WHERE activity_id = #{activityId} FOR UPDATE")
    Integer lockRemainingStock(@Param("activityId") long activityId);

    // 在同一条 SQL 的快照内读取数据库库存、版本和成功数，避免把并发提交误判为漂移。
    @Select("""
            SELECT a.id, a.total_stock, a.start_time, a.end_time, s.remain_stock, s.version,
                (SELECT COUNT(*) FROM user_coupon u WHERE u.activity_id = a.id AND u.status = 'SUCCESS')
            FROM coupon_activity a LEFT JOIN coupon_stock s ON s.activity_id = a.id
            WHERE a.id = #{activityId}
            """)
    StockAudit audit(@Param("activityId") long activityId);

    // Redis 预扣后仍用 MySQL 条件扣减兜底，避免历史缓存或恢复异常造成超卖。
    @Update("""
            UPDATE coupon_stock
            SET remain_stock = remain_stock - 1, version = version + 1
            WHERE activity_id = #{activityId} AND remain_stock > 0
            """)
    int decrementAvailableStock(@Param("activityId") long activityId);

    record StockAudit(long activityId, int totalStock, LocalDateTime startTime, LocalDateTime endTime,
                      Integer dbRemaining, Long version, long claimed) {
        public boolean isConsistent() {
            return dbRemaining != null && dbRemaining + claimed == totalStock;
        }
    }
}
