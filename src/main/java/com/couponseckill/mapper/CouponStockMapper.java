package com.couponseckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.couponseckill.entity.CouponStock;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface CouponStockMapper extends BaseMapper<CouponStock> {

    @Select("SELECT remain_stock FROM coupon_stock WHERE activity_id = #{activityId} FOR UPDATE")
    Integer lockRemainingStock(@Param("activityId") long activityId);

    // Redis 预扣后仍用 MySQL 条件扣减兜底，避免历史缓存或恢复异常造成超卖。
    @Update("""
            UPDATE coupon_stock
            SET remain_stock = remain_stock - 1, version = version + 1
            WHERE activity_id = #{activityId} AND remain_stock > 0
            """)
    int decrementAvailableStock(@Param("activityId") long activityId);
}
