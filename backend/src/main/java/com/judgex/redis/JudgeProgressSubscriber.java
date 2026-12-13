package com.judgex.redis;

import com.judgex.service.ProgressHub;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

@Component
public class JudgeProgressSubscriber {
    private static final Logger log = LoggerFactory.getLogger(JudgeProgressSubscriber.class);
    private final RedisGate gate;
    private final RedisMessageListenerContainer listener = new RedisMessageListenerContainer();

    public JudgeProgressSubscriber(RedisGate gate, JudgeProgressPublisher publisher, ProgressHub hub) {
        this.gate = gate;
        listener.setConnectionFactory(gate.template().getRequiredConnectionFactory());
        listener.addMessageListener((message, pattern) -> {
            String ping = new String(message.getBody(), StandardCharsets.UTF_8);
            if (!ping.startsWith(publisher.origin)) {
                try {
                    hub.refresh(Long.parseLong(ping.substring(ping.lastIndexOf(':') + 1)));
                } catch (NumberFormatException ignored) {
                    log.debug("Ignoring invalid judge progress hint");
                }
            }
        }, new ChannelTopic(publisher.channel));
        listener.afterPropertiesSet();
    }

    // Redis is optional, including at application startup. Lettuce reconnects a live subscription.
    @Scheduled(fixedDelay = 5000)
    public void connect() {
        if (!listener.isRunning() && gate.up()) {
            try {
                listener.start();
            } catch (RuntimeException ex) {
                log.warn("Progress subscription unavailable, retrying", ex);
            }
        }
    }

    @PreDestroy
    public void close() throws Exception {
        listener.destroy();
    }
}
