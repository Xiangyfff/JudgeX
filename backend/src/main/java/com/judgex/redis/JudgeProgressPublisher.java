package com.judgex.redis;

import com.judgex.config.JudgexProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class JudgeProgressPublisher {
    private static final Logger log = LoggerFactory.getLogger(JudgeProgressPublisher.class);
    private final RedisGate gate;
    final String channel;
    final String origin = UUID.randomUUID() + ":";

    public JudgeProgressPublisher(RedisGate gate, JudgexProps props) {
        this.gate = gate;
        channel = props.redis().keyPrefix() + "progress";
    }

    // Only a wakeup. No source, compiler output or case data crosses the channel.
    public void changed(long id) {
        try {
            if (gate.up()) {
                gate.template().convertAndSend(channel, origin + id);
            }
        } catch (RuntimeException ex) {
            log.debug("Progress ping missed for {}", id, ex);
        }
    }
}
