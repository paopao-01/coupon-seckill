package com.couponseckill.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

public interface ClaimDecisionMapper {

    String COLUMNS = "message_id, activity_id, user_id, status, failure_reason";

    @Insert("""
            INSERT INTO mq_consume_log (message_id, activity_id, user_id, status, create_time)
            VALUES (#{requestId}, #{activityId}, #{userId}, 'PROCESSING', #{createdAt})
            ON DUPLICATE KEY UPDATE message_id = message_id
            """)
    void lockOrInsert(@Param("requestId") String requestId, @Param("activityId") long activityId,
                      @Param("userId") long userId, @Param("createdAt") LocalDateTime createdAt);

    @Select("SELECT " + COLUMNS + " FROM mq_consume_log WHERE message_id = #{requestId} FOR UPDATE")
    Decision lock(@Param("requestId") String requestId);

    @Select("SELECT " + COLUMNS + " FROM mq_consume_log WHERE message_id = #{requestId}")
    Decision find(@Param("requestId") String requestId);

    @Select("""
            <script>
            SELECT message_id, activity_id, user_id, status, failure_reason FROM mq_consume_log
            WHERE message_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Decision> findBatch(@Param("ids") List<String> ids);

    @Select("SELECT " + COLUMNS + """
             FROM mq_consume_log WHERE activity_id = #{activityId} AND user_id = #{userId} AND status = 'CANCELLED'
             ORDER BY create_time DESC, message_id DESC LIMIT 1
            """)
    Decision findLatestCancellation(@Param("activityId") long activityId, @Param("userId") long userId);

    @Update("""
            UPDATE mq_consume_log SET status = #{status}, failure_reason = #{failureReason}
            WHERE message_id = #{requestId} AND status = 'PROCESSING'
            """)
    int complete(@Param("requestId") String requestId, @Param("status") String status,
                 @Param("failureReason") String failureReason);

    record Decision(String requestId, long activityId, long userId, String status, String failureReason) {
    }
}
