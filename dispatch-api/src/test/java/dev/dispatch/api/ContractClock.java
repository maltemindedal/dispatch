package dev.dispatch.api;

import dev.dispatch.core.testing.MutableClock;
import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Keep the queue between the past and future dates in the HTTP fixtures. */
@TestConfiguration(proxyBeanMethods = false)
class ContractClock {

    @Bean
    @Primary
    MutableClock contractTime() {
        return new MutableClock(Instant.parse("2026-06-01T00:00:00.123Z"));
    }
}
