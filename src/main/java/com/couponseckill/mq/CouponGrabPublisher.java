package com.couponseckill.mq;

import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.redis.CouponRedisStore;
import com.couponseckill.redis.CouponRedisStore.PendingClaim;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConversionException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;

@Component
public class CouponGrabPublisher {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponGrabPublisher.class);
    private final ConfirmedRabbitSender sender;
    private final ObjectMapper json;
    private final CouponRedisStore redis;
    private final CouponReliabilityProperties properties;
    private final Executor callbacks;

    public CouponGrabPublisher(ConfirmedRabbitSender sender, ObjectMapper json, CouponRedisStore redis,
                               CouponReliabilityProperties properties,
                               @Qualifier("applicationTaskExecutor") Executor callbacks) {
        this.sender = sender;
        this.json = json;
        this.redis = redis;
        this.properties = properties;
        this.callbacks = callbacks;
    }

    /** 同一预扣始终沿用 Redis 生成的时间及请求 ID。 */
    public void publish(String requestId, long activityId, long userId, long reservedAtMs) {
        send(new PendingClaim(activityId, userId, requestId, reservedAtMs), 0);
    }

    public void resend(PendingClaim claim) {
        send(claim, properties.resendIntervalMs());
    }

    private void send(PendingClaim claim, long intervalMs) {
        sender.whilePublishing(() -> {
            long attempt;
            try {
                attempt = redis.beginPublish(claim, properties.publishWindowMs(), intervalMs, properties.publishAttempts());
            } catch (DataAccessException exception) {
                LOGGER.warn("Publish state unavailable, activityId={}, requestId={}", claim.activityId(), claim.requestId());
                return null;
            }
            if (attempt > 0) {
                sender.send(CouponGrabRabbitConfig.EXCHANGE, CouponGrabRabbitConfig.ROUTING_KEY, message(claim),
                                () -> callbacks.execute(() -> confirm(claim)))
                        .thenAcceptAsync(routed -> {
                            if (!routed && attempt == 1) {
                                retryFirstSend(claim);
                            }
                        }, callbacks);
            }
            return null;
        });
    }

    private void confirm(PendingClaim claim) {
        try {
            redis.confirmPublish(claim);
        } catch (DataAccessException exception) {
            LOGGER.warn("Publish confirmation deferred, activityId={}, requestId={}", claim.activityId(), claim.requestId());
        }
    }

    private void retryFirstSend(PendingClaim claim) {
        try {
            send(claim, 0);
        } catch (MessageConversionException exception) {
            LOGGER.warn("Publish retry deferred, activityId={}, requestId={}", claim.activityId(), claim.requestId());
        }
    }

    private Message message(PendingClaim claim) {
        var body = new CouponGrabMessage(claim.requestId(), Long.toString(claim.activityId()),
                Long.toString(claim.userId()), claim.reservedAtMs());
        try {
            return MessageBuilder.withBody(json.writeValueAsBytes(body))
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setMessageId(claim.requestId())
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                    .build();
        } catch (JsonProcessingException exception) {
            throw new MessageConversionException("Could not encode coupon grab message", exception);
        }
    }
}
