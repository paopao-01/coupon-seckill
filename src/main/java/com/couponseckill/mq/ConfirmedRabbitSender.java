package com.couponseckill.mq;

import com.couponseckill.config.CouponReliabilityProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

@Component
class ConfirmedRabbitSender {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfirmedRabbitSender.class);
    private final RabbitTemplate rabbit;
    private final CouponReliabilityProperties properties;
    private final ReentrantReadWriteLock publishLock = new ReentrantReadWriteLock(true);
    private final AtomicInteger outstanding = new AtomicInteger();

    ConfirmedRabbitSender(RabbitTemplate rabbit, CouponReliabilityProperties properties) {
        this.rabbit = rabbit;
        this.properties = properties;
        rabbit.setMandatory(true);
        // 每次发送的 CorrelationData 保留 Return 详情，由同一个回调路径判定发送结果。
        rabbit.setReturnsCallback(returned -> { });
    }

    CompletableFuture<Boolean> send(String exchange, String routingKey, Message message) {
        return send(exchange, routingKey, message, () -> { });
    }

    CompletableFuture<Boolean> send(String exchange, String routingKey, Message message, Runnable onRouted) {
        return whilePublishing(() -> {
            var correlation = new CorrelationData();
            try {
                rabbit.send(exchange, routingKey, message, correlation);
            } catch (AmqpException exception) {
                LOGGER.warn("Publish failed, requestId={}, correlationId={}, exchange={}, routingKey={}, error={}",
                        message.getMessageProperties().getMessageId(), correlation.getId(), exchange, routingKey,
                        exception.getClass().getSimpleName());
                return CompletableFuture.completedFuture(false);
            }
            outstanding.incrementAndGet();
            correlation.getFuture().whenComplete((confirm, error) -> {
                outstanding.decrementAndGet();
                if (error == null && confirm.isAck() && correlation.getReturned() == null) {
                    onRouted.run();
                }
            });
            // 超时只结束本次业务等待。随后到达的确认仍能标记其原请求，直到 Lua 关闭补发窗口。
            return correlation.getFuture().copy().orTimeout(properties.confirmTimeoutMs(), TimeUnit.MILLISECONDS)
                    .handle((confirm, error) -> {
                        boolean routed = error == null && confirm.isAck() && correlation.getReturned() == null;
                        if (!routed) {
                            String reason = correlation.getReturned() != null ? "RETURN"
                                    : error != null ? error.getClass().getSimpleName() : "NACK";
                            LOGGER.warn("Publish unresolved, requestId={}, correlationId={}, exchange={}, routingKey={}, reason={}",
                                    message.getMessageProperties().getMessageId(), correlation.getId(), exchange, routingKey,
                                    reason);
                        }
                        return routed;
                    });
        });
    }

    <T> T whilePublishing(Supplier<T> action) {
        var lock = publishLock.readLock();
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    boolean withNoPublishing(Supplier<Boolean> action) {
        var lock = publishLock.writeLock();
        lock.lock();
        try {
            return outstanding.get() == 0 && action.get();
        } finally {
            lock.unlock();
        }
    }
}
