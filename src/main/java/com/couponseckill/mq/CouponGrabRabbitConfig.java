package com.couponseckill.mq;

import com.couponseckill.config.CouponReliabilityProperties;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CouponReliabilityProperties.class)
@PropertySource("classpath:coupon-reliability.properties")
class CouponGrabRabbitConfig {

    static final String EXCHANGE = "coupon.grab.exchange";
    static final String ROUTING_KEY = "coupon.grab.requested";
    static final String QUEUE = "coupon.grab.queue";
    static final String DEAD_EXCHANGE = "coupon.grab.dlx";
    static final String DEAD_QUEUE = "coupon.grab.dlq";
    static final String DEAD_KEY = "coupon.grab.dead";
    static final String QUARANTINE = "coupon.grab.quarantine";
    static final String MAIN_LISTENER = "coupon-grab";
    static final String DEAD_LISTENER = "coupon-grab-dead";

    @Bean
    Declarables couponGrabTopology() {
        var exchange = new DirectExchange(EXCHANGE);
        var deadLetterExchange = new DirectExchange(DEAD_EXCHANGE);
        var deadLetterQueue = QueueBuilder.durable(DEAD_QUEUE).build();
        var quarantine = QueueBuilder.durable(QUARANTINE).build();
        var queue = QueueBuilder.durable(QUEUE)
                .deadLetterExchange(DEAD_EXCHANGE).deadLetterRoutingKey(DEAD_KEY).build();
        return new Declarables(exchange, deadLetterExchange, queue, deadLetterQueue, quarantine,
                BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY),
                BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(DEAD_KEY),
                BindingBuilder.bind(quarantine).to(deadLetterExchange).with(QUARANTINE));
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
