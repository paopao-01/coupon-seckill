package com.couponseckill.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.MessageConversionException;
import org.springframework.stereotype.Component;

@Component
public class CouponGrabPublisher {

    private final RabbitTemplate rabbit;
    private final ObjectMapper json;

    public CouponGrabPublisher(RabbitTemplate rabbit, ObjectMapper json) {
        this.rabbit = rabbit;
        this.json = json;
    }

    /** 同一预扣始终沿用 Redis 生成的时间及请求 ID。 */
    public void publish(String requestId, long activityId, long userId, long reservedAtMs) {
        var body = new CouponGrabMessage(requestId, Long.toString(activityId), Long.toString(userId), reservedAtMs);
        try {
            var message = MessageBuilder.withBody(json.writeValueAsBytes(body))
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setMessageId(requestId)
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                    .build();
            rabbit.send(CouponGrabRabbitConfig.EXCHANGE, CouponGrabRabbitConfig.ROUTING_KEY, message);
        } catch (JsonProcessingException exception) {
            throw new MessageConversionException("Could not encode coupon grab message", exception);
        }
    }
}
