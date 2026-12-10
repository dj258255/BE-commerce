package com.beomsu.becommerce.settlement.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.beomsu.becommerce.personalization.UserActivityEvent;
import com.beomsu.becommerce.testsupport.SharedContainers;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 지급 지시 share group 경로를 Kafka 4.4.0 브로커 위에서 끝까지 흘린다(#559, ADR-094).
 *
 * <ul>
 *   <li>정산 200건, partition 1, share consumer 3. 은행이 지시를 받고 응답만 잃는 건 20건</li>
 *   <li>판정(측정 전 #559): 이중 지시 0 · 누락 0</li>
 *   <li>준비 신호(fetch-total &gt; 0)가 로그의 {@code Assigned partitions} 시각과 500ms 안인지 잰다</li>
 *   <li>kafka-clients 4.4.0 위에서 spring-kafka 3.3.2 의 Modulith 외부화 발행과 {@code @KafkaListener} 소비가 도는지 본다</li>
 * </ul>
 */
@Tag("integration")
@SpringBootTest
@ContextConfiguration(initializers = PayoutShareDispatchIntegrationTest.AttachKafkaLog.class)
@ActiveProfiles("kafka")
class PayoutShareDispatchIntegrationTest {

    static final int SETTLEMENTS = 200;
    static final int LOST = 20;
    static final int CONSUMERS = 3;

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.4.0"))
            // 공유 상태 토픽 복제 수 기본 3 은 브로커 하나에서 못 만든다. 안 내리면 consumer 는 STABLE 인 채 빈 poll 만 한다(#553)
            .withEnv("KAFKA_SHARE_COORDINATOR_STATE_TOPIC_REPLICATION_FACTOR", "1")
            .withEnv("KAFKA_SHARE_COORDINATOR_STATE_TOPIC_MIN_ISR", "1");

    static final ListAppender<ILoggingEvent> KAFKA_LOG = new ListAppender<>();

    /**
     * consumer 가 뜨기 전에 붙여야 첫 assignment 로그를 잡는다. 정적 초기화에서 붙이면 Spring Boot 가 로깅을
     * 초기화하며 appender 를 떼어 낸다(첫 실행에서 로그를 하나도 못 잡음). 로깅 초기화 뒤 · refresh 전에 붙인다
     */
    static class AttachKafkaLog implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            Logger internals = (Logger) LoggerFactory.getLogger("org.apache.kafka.clients.consumer.internals");
            internals.setLevel(Level.INFO);
            KAFKA_LOG.start();
            internals.addAppender(KAFKA_LOG);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "PayoutShare");
        KAFKA.start();
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("app.settlement.payout.dispatch.mode", () -> "share-group");
        registry.add("app.settlement.payout.dispatch.consumers", () -> String.valueOf(CONSUMERS));
        registry.add("app.settlement.payout.dispatch.fake-latency-ms", () -> "20");
        registry.add("app.settlement.payout.dispatch.fetch-max-wait-ms", () -> System.getProperty("psd.fetch-max-wait-ms", "500"));
        // 스케줄러는 끄고 테스트가 직접 올린다
        registry.add("app.settlement.payout.dispatch.interval-ms", () -> "3600000");
        registry.add("app.personalization.transport", () -> "KAFKA");
        registry.add("app.catalog.search.cdc.enabled", () -> "false");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PayoutDispatchService service;
    @Autowired PayoutShareConsumer consumer;
    @Autowired FakePayoutBank bank;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;

    @Test
    @DisplayName("정산 200건 · consumer 3 · 응답 유실 20건: 이중 지시 0 · 누락 0, 준비 신호는 assignment 뒤")
    void dispatchAllOnce() throws Exception {
        await(() -> consumer.readyConsumers() == CONSUMERS, 60_000, "share consumer 셋이 준비되지 않음");
        List<String> readyDiffs = readyVsAssignment();

        LocalDate today = LocalDate.now(SettlementService.SETTLEMENT_ZONE);
        List<String> refs = new ArrayList<>();
        for (int i = 0; i < SETTLEMENTS; i++) {
            String ref = "PI-SHARE-" + i;
            jdbc.update("""
                    INSERT INTO settlements (settlement_date, currency, seller_id, gross_amount, fee_amount, fee_vat_amount,
                      net_amount, item_count, status, payout_date, payout_instruction_reference, created_at)
                    VALUES (?, 'KRW', 1, 10000, 270, 27, 9703, 1, 'CREATED', ?, ?, NOW())
                    """, LocalDate.of(2000, 1, 1).plusDays(i), today.minusDays(1), ref);
            refs.add(ref);
        }
        for (int i = 0; i < LOST; i++) {
            bank.loseResponseFor(refs.get(i * (SETTLEMENTS / LOST)));
        }

        long t0 = System.currentTimeMillis();
        assertThat(service.enqueueDue(today)).isEqualTo(SETTLEMENTS);
        await(() -> sent() == SETTLEMENTS, 180_000, "SENT 가 " + SETTLEMENTS + "건에 닿지 않음");
        long elapsed = System.currentTimeMillis() - t0;

        int missing = 0;
        int multi = 0;
        for (String ref : refs) {
            int n = bank.payoutsFor(ref);
            if (n == 0) {
                missing++;
            } else if (n > 1) {
                multi++;
            }
        }
        Map<String, Integer> byOwner = new HashMap<>();
        jdbc.query("SELECT owner, COUNT(*) FROM settlement_payout_dispatch GROUP BY owner",
                rs -> { byOwner.put(rs.getString(1), rs.getInt(2)); });
        Integer takeovers = jdbc.queryForObject("SELECT COUNT(*) FROM settlement_payout_dispatch WHERE attempts > 1", Integer.class);

        System.out.printf("PSD | 정산 %d | consumer %d | 응답 유실 %d | SENT %d | 은행 지급 %d | 누락 %d | 두 번 넘게 %d | 은행 중복 %d"
                        + " | 조회 %d | 작은 token 거절 %d | 두 번 넘게 시도한 행 %d | 걸린 시간 %dms | consumer별 마지막 주인 %s%n",
                SETTLEMENTS, CONSUMERS, LOST, sent(), bank.acceptedCount(), missing, multi, bank.duplicatePayouts(),
                bank.lookups(), bank.staleRejected(), takeovers, elapsed, byOwner);

        assertThat(missing).as("누락").isZero();
        assertThat(multi).as("이중 지시").isZero();
        assertThat(bank.duplicatePayouts()).as("은행이 센 중복").isZero();
        assertThat(bank.lookups()).as("응답 유실 건은 다시 배달된 시도가 조회한다").isGreaterThanOrEqualTo(LOST);

        kafkaListenerConsumesOn4x();
    }

    /** consumer 마다 (준비 신호 시각 − 로그의 assignment 시각). #559 예측: 500ms 안 */
    private List<String> readyVsAssignment() {
        Pattern client = Pattern.compile("clientId=([^,\\]]+)");
        Map<String, Long> assignedAt = new HashMap<>();
        for (ILoggingEvent e : List.copyOf(KAFKA_LOG.list)) {
            String msg = e.getFormattedMessage();
            if (msg.contains("Assigned partitions") && msg.contains(PayoutDispatchRequested.TOPIC)) {
                Matcher m = client.matcher(msg);
                if (m.find()) {
                    assignedAt.putIfAbsent(m.group(1), e.getTimeStamp());
                }
            }
        }
        List<String> ids = consumer.consumerIds();
        List<Long> ready = consumer.readyAt();
        List<String> out = new ArrayList<>();
        List<Long> diffs = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            Long a = assignedAt.get(ids.get(i));
            assertThat(a).as("assignment 로그를 못 찾음 " + ids.get(i)).isNotNull();
            long diff = ready.get(i) - a;
            diffs.add(diff);
            out.add(ids.get(i).replaceAll(".*-", "c") + " " + diff + "ms");
        }
        System.out.println("PSD 준비 신호 − assignment | " + String.join(" | ", out));
        // #559 측정 전 기준은 500ms 안이었고 두 번 틀렸다(poll 뒤에 볼 때 1,005~1,014ms, 따로 볼 때 566ms).
        // 첫 ShareFetch 는 빈 토픽에서 fetch.max.wait.ms(기본 500ms)를 채우고 응답한다. 이 신호의 늦음은 그 값 +
        // 감시 간격(50ms) 근처다. 아래 상한은 결과를 본 뒤 정한 회귀 가드다(이슈 #559 댓글에 판정 순서대로 적음)
        for (long d : diffs) {
            assertThat(d).as("준비 신호는 assignment 뒤, fetch.max.wait + 감시 50ms + 여유 100ms 안")
                    .isBetween(0L, Long.getLong("psd.fetch-max-wait-ms", 500L) + 150);
        }
        return out;
    }

    /** spring-kafka 3.3.2 의 {@code @KafkaListener}(개인화 컨텍스트)가 kafka-clients 4.4.0 위에서 소비하고 커밋하는지 */
    private void kafkaListenerConsumesOn4x() throws Exception {
        tx.executeWithoutResult(s -> events.publishEvent(
                new UserActivityEvent(42L, 7L, "VIEW", 1L, Instant.now(), "payout-share-test")));
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            await(() -> {
                try {
                    var offsets = admin.listConsumerGroupOffsets("be-commerce-personalization-context")
                            .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
                    return offsets.values().stream().mapToLong(o -> o == null ? 0 : o.offset()).sum() >= 1;
                } catch (Exception e) {
                    return false;
                }
            }, 60_000, "@KafkaListener 가 user.activity 를 커밋하지 않음");
            System.out.println("PSD @KafkaListener | user.activity 커밋 확인(spring-kafka 3.3.2 + kafka-clients 4.4.0)");
        }
    }

    private int sent() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM settlement_payout_dispatch WHERE status = 'SENT'", Integer.class);
        return n == null ? 0 : n;
    }

    private static void await(BooleanSupplier cond, long timeoutMs, String failure) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(failure);
            }
            Thread.sleep(100);
        }
    }
}
