package com.couponseckill.mq;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class CouponGrabRabbitConfig {

    static final String EXCHANGE = "coupon.grab.exchange";
    static final String ROUTING_KEY = "coupon.grab.requested";
    static final String QUEUE = "coupon.grab.queue";

    @Bean
    Declarables couponGrabTopology() {
        var exchange = new DirectExchange(EXCHANGE);
        var deadLetterExchange = new DirectExchange("coupon.grab.dlx");
        var deadLetterQueue = QueueBuilder.durable("coupon.grab.dlq").build();
        String deadLetterRoutingKey = "coupon.grab.dead";
        var queue = QueueBuilder.durable(QUEUE)
                .deadLetterExchange(deadLetterExchange.getName()).deadLetterRoutingKey(deadLetterRoutingKey).build();
        return new Declarables(exchange, deadLetterExchange, queue, deadLetterQueue,
                BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY),
                BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(deadLetterRoutingKey));
    }

    @Bean
    SimpleRabbitListenerContainerFactory couponGrabListenerFactory(SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory, @Value("${spring.rabbitmq.listener.simple.prefetch:16}") int prefetch) {
        if (prefetch < 1) {
            throw new IllegalArgumentException("Coupon grab prefetch must be positive");
        }
        var factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setPrefetchCount(prefetch);
        return factory;
    }
}
