package com.couponseckill.mq;

import com.couponseckill.service.CouponGrabService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.util.UUID;

@Component
class CouponGrabListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponGrabListener.class);

    private final CouponGrabService claims;
    private final ObjectMapper json;

    CouponGrabListener(CouponGrabService claims, ObjectMapper json) {
        this.claims = claims;
        this.json = json;
    }

    @RabbitListener(queues = CouponGrabRabbitConfig.QUEUE, containerFactory = "couponGrabListenerFactory")
    public void consume(Message delivery, Channel channel) throws IOException {
        long tag = delivery.getMessageProperties().getDeliveryTag();
        String requestId;
        long activityId;
        long userId;
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(delivery.getBody());
            requestId = body.path("requestId").textValue();
            var reservedAt = body.path("reservedAtMs");
            if (!MessageProperties.CONTENT_TYPE_JSON.equals(delivery.getMessageProperties().getContentType())
                    || requestId == null || !UUID.fromString(requestId).toString().equals(requestId)
                    || !requestId.equals(delivery.getMessageProperties().getMessageId())
                    || !reservedAt.isIntegralNumber() || !reservedAt.canConvertToLong() || reservedAt.longValue() <= 0) {
                throw new IllegalArgumentException("Invalid coupon grab message");
            }
            activityId = parseId(body.path("activityId").textValue());
            userId = parseId(body.path("userId").textValue());
        } catch (IOException | IllegalArgumentException exception) {
            LOGGER.warn("Rejected malformed coupon grab message, deliveryTag={}", tag);
            channel.basicReject(tag, false);
            return;
        }

        try {
            claims.completeClaim(activityId, userId, requestId);
        } catch (DataAccessException | TransactionException | IllegalStateException exception) {
            // 阶段 3 由 Broker 路由至死信队列。失败时继续保留预扣，等待核对 MySQL 终态。
            LOGGER.warn("Coupon grab transaction failed, activityId={}, requestId={}, error={}",
                    activityId, requestId, exception.getClass().getSimpleName());
            channel.basicReject(tag, false);
            return;
        }
        // 只有事务代理完成提交后才确认。提交后断线会重投，由同一请求决议去重。
        channel.basicAck(tag, false);
    }

    private static long parseId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Invalid coupon grab ID");
        }
        return Long.parseLong(id);
    }
}
