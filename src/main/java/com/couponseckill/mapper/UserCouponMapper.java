package com.couponseckill.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

public interface UserCouponMapper {

    @Select("SELECT request_id FROM user_coupon WHERE activity_id = #{activityId} AND user_id = #{userId}")
    String findRequestId(@Param("activityId") long activityId, @Param("userId") long userId);

    // 并发插入冲突后使用锁定读，避免普通查询继续读取本事务早先建立的快照。
    @Select("""
            SELECT request_id FROM user_coupon
            WHERE activity_id = #{activityId} AND user_id = #{userId} FOR UPDATE
            """)
    String lockRequestId(@Param("activityId") long activityId, @Param("userId") long userId);

    @Insert("""
            INSERT INTO user_coupon (activity_id, user_id, request_id, status, create_time)
            VALUES (#{activityId}, #{userId}, #{requestId}, 'SUCCESS', #{createdAt})
            """)
    int insertClaim(@Param("activityId") long activityId, @Param("userId") long userId,
                    @Param("requestId") String requestId, @Param("createdAt") LocalDateTime createdAt);
}
