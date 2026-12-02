package com.couponseckill.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface UserCouponMapper {

    @Select("SELECT request_id FROM user_coupon WHERE activity_id = #{activityId} AND user_id = #{userId}")
    String findRequestId(@Param("activityId") long activityId, @Param("userId") long userId);

    // 领取事务在锁定库存后读取已提交的领取记录。
    @Select("""
            SELECT request_id FROM user_coupon
            WHERE activity_id = #{activityId} AND user_id = #{userId} FOR UPDATE
            """)
    String lockRequestId(@Param("activityId") long activityId, @Param("userId") long userId);

    @Select("""
            SELECT user_id, request_id FROM user_coupon
            WHERE activity_id = #{activityId} AND user_id > #{afterUserId} AND status = 'SUCCESS'
            ORDER BY user_id LIMIT #{limit}
            """)
    List<ClaimedUser> scanSuccessful(@Param("activityId") long activityId, @Param("afterUserId") long afterUserId,
                                     @Param("limit") int limit);

    @Insert("""
            INSERT INTO user_coupon (activity_id, user_id, request_id, status, create_time)
            VALUES (#{activityId}, #{userId}, #{requestId}, 'SUCCESS', #{createdAt})
            """)
    int insertClaim(@Param("activityId") long activityId, @Param("userId") long userId,
                    @Param("requestId") String requestId, @Param("createdAt") LocalDateTime createdAt);

    record ClaimedUser(long userId, String requestId) {
    }
}
