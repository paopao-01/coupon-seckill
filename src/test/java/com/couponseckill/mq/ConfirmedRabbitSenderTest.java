package com.couponseckill.mq;

import com.couponseckill.config.CouponReliabilityProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ConfirmedRabbitSenderTest {

    @Mock
    private RabbitTemplate rabbit;
    private ConfirmedRabbitSender sender;
    private final Message message = new Message(new byte[0], new MessageProperties());

    @BeforeEach
    void setUp() {
        sender = new ConfirmedRabbitSender(rabbit, new CouponReliabilityProperties(1000, 1000, 3000, 4, 3, 10, 10));
    }

    @Test
    void distinguishesReturnFromRoutingSuccessAndCorrelatesEachAttempt() {
        var first = sender.send("exchange", "key", message);
        var second = sender.send("exchange", "key", message);
        var data = ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbit, times(2)).send(eq("exchange"), eq("key"), eq(message), data.capture());
        var returned = data.getAllValues().get(0);
        var routed = data.getAllValues().get(1);
        assertThat(returned.getId()).isNotEqualTo(routed.getId());

        returned.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", "exchange", "key"));
        returned.getFuture().complete(new CorrelationData.Confirm(true, null));
        routed.getFuture().complete(new CorrelationData.Confirm(true, null));

        assertThat(first.join()).isFalse();
        assertThat(second.join()).isTrue();
    }

    @Test
    void timeoutKeepsOutstandingConfirmAndProcessesLateAck() {
        var callbacks = new AtomicInteger();
        var result = sender.send("exchange", "key", message, callbacks::incrementAndGet);
        var data = ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbit).send(eq("exchange"), eq("key"), eq(message), data.capture());

        assertThat(result.join()).isFalse();
        assertThat(callbacks.get()).isZero();
        assertThat(sender.withNoPublishing(() -> true)).isFalse();
        data.getValue().getFuture().complete(new CorrelationData.Confirm(true, null));
        assertThat(sender.withNoPublishing(() -> true)).isTrue();
        assertThat(callbacks.get()).isEqualTo(1);
        assertThat(result.join()).isFalse();
    }
}
