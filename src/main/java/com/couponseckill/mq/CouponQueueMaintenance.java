package com.couponseckill.mq;

import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

@Component
public class CouponQueueMaintenance {

    private final RabbitListenerEndpointRegistry listeners;
    private final AmqpAdmin admin;
    private final ConfirmedRabbitSender sender;

    public CouponQueueMaintenance(RabbitListenerEndpointRegistry listeners, AmqpAdmin admin, ConfirmedRabbitSender sender) {
        this.listeners = listeners;
        this.admin = admin;
        this.sender = sender;
    }

    /** 本地单实例维护期间暂停并复核两个队列。无消费者时待确认的投递也必须已收敛。 */
    public synchronized boolean whenDrained(Supplier<Boolean> action) {
        List<MessageListenerContainer> paused = new ArrayList<>();
        try {
            for (String id : List.of(CouponGrabRabbitConfig.MAIN_LISTENER, CouponGrabRabbitConfig.DEAD_LISTENER)) {
                MessageListenerContainer listener = listeners.getListenerContainer(id);
                if (listener == null) {
                    return false;
                }
                if (listener.isRunning()) {
                    paused.add(listener);
                    listener.stop();
                }
            }
            return sender.withNoPublishing(() -> empty(CouponGrabRabbitConfig.QUEUE)
                    && empty(CouponGrabRabbitConfig.DEAD_QUEUE) && action.get());
        } finally {
            paused.forEach(MessageListenerContainer::start);
        }
    }

    private boolean empty(String queue) {
        var state = admin.getQueueInfo(queue);
        return state != null && state.getConsumerCount() == 0 && state.getMessageCount() == 0;
    }
}
