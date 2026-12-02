package com.couponseckill.mq;

import com.couponseckill.config.CouponReliabilityProperties;
import com.couponseckill.redis.CouponRedisStore.PendingClaim;
import com.couponseckill.service.CouponClaimRecovery;
import com.couponseckill.service.CouponGrabService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
class CouponGrabListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(CouponGrabListener.class);
    private static final String FAILURE = "coupon-failure";
    private static final String ATTEMPTS = "coupon-attempts";

    private final CouponGrabService claims;
    private final CouponClaimRecovery recovery;
    private final ConfirmedRabbitSender sender;
    private final ObjectMapper json;
    private final CouponReliabilityProperties properties;

    CouponGrabListener(CouponGrabService claims, CouponClaimRecovery recovery, ConfirmedRabbitSender sender,
                       ObjectMapper json, CouponReliabilityProperties properties) {
        this.claims = claims;
        this.recovery = recovery;
        this.sender = sender;
        this.json = json;
        this.properties = properties;
    }

    @RabbitListener(id = CouponGrabRabbitConfig.MAIN_LISTENER, queues = CouponGrabRabbitConfig.QUEUE,
            containerFactory = "couponGrabListenerFactory")
    public void consume(Message delivery, Channel channel) throws IOException {
        long tag = delivery.getMessageProperties().getDeliveryTag();
        PendingClaim claim;
        try {
            claim = decode(delivery);
        } catch (IOException | IllegalArgumentException exception) {
            LOGGER.warn("Rejected malformed coupon grab message, deliveryTag={}", tag);
            forward(delivery, channel, CouponGrabRabbitConfig.DEAD_KEY, "INVALID_MESSAGE", 0);
            return;
        }

        for (int attempt = 1; attempt <= properties.consumeAttempts(); attempt++) {
            try {
                // 每次调用进入新的 MySQL 事务。提交后断线重投会命中同一终态。
                sender.whilePublishing(() -> {
                    claims.completeClaim(claim.activityId(), claim.userId(), claim.requestId());
                    return null;
                });
                channel.basicAck(tag, false);
                return;
            } catch (IllegalArgumentException exception) {
                LOGGER.warn("Rejected coupon message identity, activityId={}, requestId={}",
                        claim.activityId(), claim.requestId());
                forward(delivery, channel, CouponGrabRabbitConfig.DEAD_KEY, "INVALID_IDENTITY", attempt);
                return;
            } catch (DataAccessException | TransactionException | IllegalStateException exception) {
                LOGGER.warn("Coupon transaction failed, activityId={}, requestId={}, attempt={}, error={}",
                        claim.activityId(), claim.requestId(), attempt, exception.getClass().getSimpleName());
                if (attempt == properties.consumeAttempts()) {
                    forward(delivery, channel, CouponGrabRabbitConfig.DEAD_KEY, "PROCESSING_FAILED", attempt);
                    return;
                }
                if (!backOff()) {
                    channel.basicNack(tag, false, true);
                    return;
                }
            }
        }
    }

    @RabbitListener(id = CouponGrabRabbitConfig.DEAD_LISTENER, queues = CouponGrabRabbitConfig.DEAD_QUEUE,
            containerFactory = "couponGrabListenerFactory")
    public void consumeDeadLetter(Message delivery, Channel channel) throws IOException {
        long tag = delivery.getMessageProperties().getDeliveryTag();
        PendingClaim claim;
        try {
            claim = decode(delivery);
        } catch (IOException | IllegalArgumentException exception) {
            quarantine(delivery, channel, "INVALID_MESSAGE");
            return;
        }

        boolean processingFailed = isProcessingFailure(delivery.getMessageProperties());
        boolean settled;
        try {
            settled = sender.whilePublishing(() -> recovery.recoverDeadLetter(claim, processingFailed));
        } catch (IllegalArgumentException exception) {
            settled = false;
        } catch (DataAccessException | TransactionException | IllegalStateException exception) {
            LOGGER.warn("Dead letter settlement deferred, activityId={}, requestId={}, error={}",
                    claim.activityId(), claim.requestId(), exception.getClass().getSimpleName());
            backOff();
            channel.basicNack(tag, false, true);
            return;
        }
        if (settled) {
            channel.basicAck(tag, false);
        } else {
            quarantine(delivery, channel, processingFailed ? "UNVERIFIED_CLAIM" : "UNVERIFIED_ORIGIN");
        }
    }

    private void quarantine(Message delivery, Channel channel, String reason) throws IOException {
        LOGGER.warn("Quarantined coupon delivery, deliveryTag={}, reason={}",
                delivery.getMessageProperties().getDeliveryTag(), reason);
        forward(delivery, channel, CouponGrabRabbitConfig.QUARANTINE, reason, null);
    }

    private void forward(Message delivery, Channel channel, String route, String reason, Integer attempts)
            throws IOException {
        var copy = MessageBuilder.fromMessage(delivery).setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        if (attempts == null) {
            copy.setHeader("coupon-quarantine-reason", reason);
        } else {
            copy.setHeader(FAILURE, reason).setHeader(ATTEMPTS, attempts);
        }
        long tag = delivery.getMessageProperties().getDeliveryTag();
        // 只有目标队列确认路由后才 ACK 源投递，失败时保留源消息。
        if (sender.send(CouponGrabRabbitConfig.DEAD_EXCHANGE, route, copy.build()).join()) {
            channel.basicAck(tag, false);
        } else {
            backOff();
            channel.basicNack(tag, false, true);
        }
    }

    private boolean backOff() {
        try {
            Thread.sleep(properties.retryDelayMs());
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isProcessingFailure(MessageProperties message) {
        Object reason = message.getHeader(FAILURE);
        if (reason != null) {
            return "PROCESSING_FAILED".equals(reason) && message.getHeader(ATTEMPTS) instanceof Number attempts
                    && attempts.intValue() > 0;
        }
        // 阶段 3 的合法死信由 Broker 添加主队列的 rejected 记录。
        List<Map<String, ?>> deaths = message.getXDeathHeader();
        return deaths != null && deaths.stream().anyMatch(death ->
                CouponGrabRabbitConfig.QUEUE.equals(death.get("queue")) && "rejected".equals(death.get("reason")));
    }

    private PendingClaim decode(Message delivery) throws IOException {
        var body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(delivery.getBody());
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Invalid coupon grab message");
        }
        String requestId = body.path("requestId").textValue();
        var reservedAt = body.path("reservedAtMs");
        if (!MessageProperties.CONTENT_TYPE_JSON.equals(delivery.getMessageProperties().getContentType())
                || requestId == null || !UUID.fromString(requestId).toString().equals(requestId)
                || !requestId.equals(delivery.getMessageProperties().getMessageId())
                || !reservedAt.isIntegralNumber() || !reservedAt.canConvertToLong() || reservedAt.longValue() <= 0) {
            throw new IllegalArgumentException("Invalid coupon grab message");
        }
        return new PendingClaim(parseId(body.path("activityId").textValue()), parseId(body.path("userId").textValue()),
                requestId, reservedAt.longValue());
    }

    private static long parseId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Invalid coupon grab ID");
        }
        return Long.parseLong(id);
    }
}
