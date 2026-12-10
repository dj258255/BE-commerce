package com.beomsu.becommerce.settlement.internal;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 지급 지시 share group 경로(#559, ADR-094). {@code app.settlement.payout.dispatch.mode=share-group} 일 때만 뜬다.
 *
 * <p>기본(admin)은 지금처럼 어드민 확정과 거래내역 대사만 있다. share-group 은 kafka 프로파일과 함께 켠다.
 * 지급 확정은 어느 쪽이든 거래내역 대사가 한다. 이 경로는 그 앞의 "은행에 지시를 보내는 일"만 맡는다.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(PayoutDispatchProperties.class)
@ConditionalOnProperty(name = "app.settlement.payout.dispatch.mode", havingValue = "share-group")
class PayoutDispatchConfig {

    private static final Logger log = LoggerFactory.getLogger(PayoutDispatchConfig.class);

    @Bean
    FakePayoutBank fakePayoutBank(PayoutDispatchProperties props) {
        if (!"fake".equals(props.bank())) {
            throw new IllegalStateException("지급 은행 어댑터는 fake 만 있다: " + props.bank());
        }
        log.warn("[payout-dispatch] 가짜 은행(메모리)으로 지급 지시를 보낸다. 개발 · 테스트 전용");
        return new FakePayoutBank(props.fakeLatencyMs());
    }

    @Bean
    PayoutDispatcher payoutDispatcher(JdbcTemplate jdbc, PlatformTransactionManager txm, PayoutBank bank,
                                      PayoutDispatchProperties props) {
        return new PayoutDispatcher(jdbc, new TransactionTemplate(txm), bank, props.leaseMs(), Clock.systemUTC());
    }

    @Bean
    PayoutDispatchService payoutDispatchService(JdbcTemplate jdbc, ApplicationEventPublisher events,
                                                @Value("${app.batch.read-chunk-size:500}") int chunk) {
        return new PayoutDispatchService(jdbc, events, chunk);
    }

    @Bean
    PayoutShareConsumer payoutShareConsumer(@Value("${spring.kafka.bootstrap-servers:}") String bootstrap,
                                            PayoutDispatchProperties props, PayoutDispatcher dispatcher,
                                            ObjectMapper objectMapper, MeterRegistry meters) {
        if (bootstrap == null || bootstrap.isBlank()) {
            throw new IllegalStateException("지급 지시 share-group 경로는 kafka 프로파일(브로커 주소)이 필요하다");
        }
        return new PayoutShareConsumer(bootstrap, props, dispatcher, objectMapper, meters);
    }

    /**
     * assignment 를 받은 consumer 가 하나도 없으면 OUT_OF_SERVICE. 지급 지시를 떼어 따로 배포할 때 readiness 그룹에
     * 넣는다. 지금은 웹과 한 프로세스라 readiness 그룹에 넣지 않는다(지시가 몇 초 늦는 것으로 웹을 막지 않는다).
     */
    @Bean
    HealthIndicator payoutConsumerHealthIndicator(PayoutShareConsumer consumer) {
        return () -> {
            int ready = consumer.readyConsumers();
            Health.Builder b = ready > 0 ? Health.up() : Health.outOfService();
            return b.withDetail("readyConsumers", ready)
                    .withDetail("consumers", consumer.totalConsumers())
                    .withDetail("sinceStartMs", consumer.sinceStartMs())
                    .build();
        };
    }
}
