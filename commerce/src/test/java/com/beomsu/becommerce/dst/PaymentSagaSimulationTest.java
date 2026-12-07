package com.beomsu.becommerce.dst;

import com.beomsu.becommerce.order.compensation.CompensationService;
import com.beomsu.becommerce.order.internal.CheckoutService;
import com.beomsu.becommerce.order.internal.OrderLine;
import com.beomsu.becommerce.order.recovery.CheckoutRecoveryService;
import com.beomsu.becommerce.order.recovery.OrderExpiryService;
import com.beomsu.becommerce.payment.recovery.PaymentRecoveryService;
import com.beomsu.becommerce.payment.webhook.WebhookPendingScheduler;
import com.beomsu.becommerce.payment.webhook.WebhookService;
import com.beomsu.becommerce.reconciliation.integrity.IntegrityCheckService;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.shared.AppClock;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 결제 사가 결정적 시뮬레이션(#543).
 *
 * <p>시드 하나가 세계 하나다. 고객 2명, 재고가 모자랄 수 있는 상품 1개, 주문 2~3건을 만들고, 주문마다 결제 요청을
 * 1~3번(카드를 바꾼 재시도) 보낸다. PG는 시드에 따라 승인 · 거절 · 응답 유실(승인됨) · 요청 유실 · 늦은 승인을
 * 고르고, 승인되면 웹훅을 0~2번 보낸다. 복구 배치 · 멈춘 체크아웃 복구 · 망취소 · 웹훅 재시도 · 주문 만료가
 * 주기적으로 끼어들고, PG 승인 응답을 기다리던 프로세스가 5% 확률로 그 자리에서 죽는다.
 *
 * <p>20분을 돌린 뒤 새 요청 없이 배치만 돌려 정지 상태로 만들고 불변식을 본다.
 * <ul>
 *   <li>ADR-069 정합성 불변식 10개(유예 0)</li>
 *   <li>PG 진실 대비 DB: PG에서 살아 있는 승인은 우리 DB에서 DONE이고 주문은 PAID, 주문당 살아 있는 승인 1건 이하,
 *       우리 DB의 DONE은 PG에서 승인</li>
 *   <li>포인트: PAID 주문의 활성 예약은 쓴 포인트와 같고, 그 밖의 주문은 0</li>
 *   <li>정지 상태에 결제 진행 중 · 결과 모름이 남지 않음</li>
 * </ul>
 *
 * <p>실행: {@code ./gradlew -p commerce dstTest -Ddst.seeds=200} · 시드 하나 다시 보기 {@code -Ddst.seed=17}
 */
@Tag("dst")
@SpringBootTest(properties = {
        "spring.main.allow-bean-definition-overriding=true",
        // 빈은 만들되 실제 스케줄은 사실상 돌지 않게 한다. 시뮬레이터가 retryPending()을 틱으로 부른다
        "app.webhook.pending-retry.enabled=true",
        "app.webhook.pending-interval-ms=86400000"})
@Import(PaymentSagaSimulationTest.SimConfig.class)
@DisplayName("결제 사가 결정적 시뮬레이션 — 시드마다 순서를 섞고 정지 상태 불변식을 본다")
class PaymentSagaSimulationTest {

    static final int PRICE = 10_000;
    static final int POINT_BALANCE = 5_000;
    static final int POINT_USE = 2_000;

    @TestConfiguration
    static class SimConfig {
        /** 기존 FakePgClient 자리(pgDelegate)를 덮어쓴다. ResilientPgClient는 운영 그대로 감싼다. */
        @Bean(name = "fakePgClient")
        @Qualifier("pgDelegate")
        SimPgClient fakePgClient() {
            return new SimPgClient();
        }

        @Bean(name = {"taskExecutor", "applicationTaskExecutor"})
        SimTaskExecutor taskExecutor() {
            return new SimTaskExecutor();
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry props) {
        SharedContainers.register(props, "PaymentSagaDst");
    }

    @Autowired CheckoutService checkout;
    @Autowired PaymentRecoveryService paymentRecovery;
    @Autowired CheckoutRecoveryService checkoutRecovery;
    @Autowired CompensationService compensation;
    @Autowired WebhookService webhooks;
    @Autowired WebhookPendingScheduler webhookPending;
    @Autowired OrderExpiryService orderExpiry;
    @Autowired IncompleteEventPublications incompletePublications;
    @Autowired IntegrityCheckService integrity;
    @Autowired JdbcTemplate jdbc;
    @Autowired SimPgClient pg;
    @Autowired SimTaskExecutor executor;

    private static int runCounter;
    private Instant nextStart = Instant.now().plus(Duration.ofHours(1));

    @AfterEach
    void resetClock() {
        AppClock.reset();
        pg.attach(null, key -> { });
        executor.attach(null);
    }

    @Test
    @DisplayName("시드마다 정지 상태 불변식이 성립한다")
    void invariantsHoldForEverySeed() {
        Long single = Long.getLong("dst.seed");
        long from = single != null ? single : Long.getLong("dst.from", 1L);
        long count = single != null ? 1 : Long.getLong("dst.seeds", 30L);
        List<String> failed = new ArrayList<>();
        Map<String, Integer> coverage = new java.util.TreeMap<>();
        boolean print = Boolean.getBoolean("dst.print");
        long started = System.nanoTime();
        for (long seed = from; seed < from + count; seed++) {
            Outcome out = runSeed(seed);
            tally(out.events, coverage);
            if (print) {
                System.out.println("=== seed=" + seed + "\n" + String.join("\n", out.events));
            }
            if (!out.violations.isEmpty()) {
                failed.add("seed " + seed + ": " + out.violations);
                System.out.println("=== 위반 seed=" + seed + " " + out.violations + "\n" + String.join("\n", out.events));
                break;   // 첫 위반에서 멈춘다. 그 시드 하나로 다시 돌리면 같은 위반이 나야 한다
            }
        }
        long ms = (System.nanoTime() - started) / 1_000_000;
        System.out.printf("DST seeds=%d from=%d elapsed=%dms asyncToSim=%d%n", count, from, ms, executor.submittedToSim());
        System.out.println("DST coverage " + coverage);
        assertThat(failed).isEmpty();
    }

    @Test
    @DisplayName("같은 시드는 같은 사건 로그를 만든다")
    void sameSeedSameEvents() {
        // 지금까지 위반을 냈던 시드들. 짧게 끝나는 세계 하나로는 결정성을 말할 수 없어 여럿을 본다
        Long one = Long.getLong("dst.determinism-seed");
        long[] seeds = one != null ? new long[] {one} : new long[] {15, 28, 199, 1340};
        int lines = 0;
        for (long seed : seeds) {
            Outcome a = runSeed(seed);
            Outcome b = runSeed(seed);
            assertThat(b.events).as("seed %d", seed).isEqualTo(a.events);
            lines += a.events.size();
        }
        assertThat(lines).isGreaterThan(40);
    }

    record Outcome(List<String> events, List<String> violations) {
    }

    /**
     * 위반 0이 "그 상황이 안 일어나서 0"이 아님을 보이려고 사건 종류를 센다. PG 운명 다섯 가지, 프로세스 죽음,
     * 복구가 확정한 건, 웹훅, 망취소, 고객이 받은 결과가 모두 0보다 커야 시드 묶음이 의미가 있다.
     */
    static void tally(List<String> events, Map<String, Integer> coverage) {
        for (String e : events) {
            String body = e.substring(e.indexOf("s ") + 2);
            String key = null;
            if (body.startsWith("pg.approve(resend)")) {
                key = "pg.resend";
            } else if (body.startsWith("pg.approve")) {
                key = "pg." + body.substring(body.indexOf("fate=") + 5, body.indexOf(" ->"));
            } else if (body.startsWith("pg late-approved")) {
                key = "pg.late-approved";
            } else if (body.startsWith("pg.cancel")) {
                key = body.contains("CANCELED") ? "pg.cancel.ok" : "pg.cancel.none";
            } else if (body.startsWith("crash")) {
                key = "crash";
            } else if (body.startsWith("client") && body.contains("->")) {
                key = "client " + body.substring(body.indexOf("->") + 3).replaceAll("[0-9]", "");
            } else if (body.contains(" -> ") && body.startsWith("client-")) {
                key = "client " + body.substring(body.indexOf(" -> ") + 4);
            } else if (body.contains("handled=")) {
                key = body.substring(0, body.indexOf(" handled="));
            } else if (body.contains(" !! ")) {
                key = "error " + body.substring(body.indexOf(" !! ") + 4, body.indexOf(':', body.indexOf(" !! ")));
            }
            if (key != null) {
                coverage.merge(key, 1, Integer::sum);
            }
        }
    }

    Outcome runSeed(long seed) {
        int run = ++runCounter;
        SimScheduler.SimClock clock = new SimScheduler.SimClock(nextStart);
        AppClock.useForTesting(clock);
        SimScheduler sim = new SimScheduler(seed, clock);
        sim.crashPercent(5);
        pg.attach(sim, body -> webhooks.handleUnsigned(body));
        executor.attach(sim);
        Random rnd = sim.random();

        // 세계 만들기: 실행마다 겹치지 않는 식별자, 사건 로그에는 별칭
        String prefix = "r" + run + "-";
        Map<String, String> alias = new LinkedHashMap<>();
        sim.redactor(msg -> {
            String out = msg.replace(prefix, "");
            for (Map.Entry<String, String> e : alias.entrySet()) {
                out = out.replace(e.getKey(), e.getValue());
            }
            return out;
        });
        long base = 954_300_000L + run * 10L;
        long[] users = {base + 1, base + 2};
        for (long u : users) {
            jdbc.update("INSERT INTO point_accounts (user_id, balance, version) VALUES (?, ?, 0)", u, POINT_BALANCE);
        }
        long product = base + 5;
        int stock = 1 + rnd.nextInt(3);
        jdbc.update("INSERT INTO products (product_id, name, price) VALUES (?, ?, ?)", product, "DST " + product, PRICE);
        jdbc.update("INSERT INTO stock (product_id, quantity, version) VALUES (?, ?, 0)", product, stock);

        int orders = 2 + rnd.nextInt(2);
        List<SimOrder> made = new ArrayList<>();
        for (int i = 1; i <= orders; i++) {
            long user = users[rnd.nextInt(users.length)];
            String orderNo = checkout.createOrder(user, List.of(new OrderLine(product, 1))).orderNo();
            alias.put(orderNo, "o" + i);
            long points = rnd.nextBoolean() ? 0 : POINT_USE;
            made.add(new SimOrder("o" + i, orderNo, user, points));
        }
        sim.log("world stock=" + stock + " orders=" + orders);

        for (SimOrder o : made) {
            int attempts = 1 + rnd.nextInt(3);
            for (int a = 1; a <= attempts; a++) {
                String key = prefix + o.label + "-a" + a;
                Duration at = a == 1 ? Duration.ZERO : Duration.ofSeconds(5 + rnd.nextInt(900));
                sim.schedule(at, "client-" + o.label + "-a" + a, () -> pay(sim, o, key));
            }
        }
        recurring(sim, "recover-unknown", Duration.ofSeconds(60), () -> paymentRecovery.recoverUnknownPayments());
        recurring(sim, "recover-stuck", Duration.ofMinutes(5), () -> checkoutRecovery.recoverStuckCheckouts());
        recurring(sim, "compensation", Duration.ofMinutes(2), () -> compensation.processPending());
        recurring(sim, "webhook-pending", Duration.ofSeconds(30), () -> {
            webhookPending.retryPending();
            return -1;
        });

        sim.run(Duration.ofMinutes(20));

        // 정지 단계: 새 요청 없이, 죽는 일 없이, 배치만 돌려 모든 것이 확정되게 한다
        sim.dropOwnTimers(name -> name.startsWith("pg-") || name.startsWith("webhook-"));
        sim.crashPercent(0);
        for (int round = 1; round <= 14; round++) {
            Instant roundEnd = clock.instant().plus(Duration.ofMinutes(10));
            sim.run(Duration.ofMinutes(10));   // 그 사이에 오는 늦은 승인 · 웹훅
            if (clock.instant().isBefore(roundEnd)) {
                clock.set(roundEnd);
            }
            sim.spawn("settle-" + round, () -> {
                incompletePublications.resubmitIncompletePublications(p -> true);
                paymentRecovery.recoverUnknownPayments();
                checkoutRecovery.recoverStuckCheckouts();
                compensation.processPending();
                webhookPending.retryPending();
            });
            sim.run(Duration.ZERO);
        }
        sim.spawn("expire", () -> sim.log("expired=" + orderExpiry.expireOverdue(AppClock.now())));
        sim.run(Duration.ZERO);

        List<String> violations = check(sim, made);
        sim.unexpected().forEach(t -> violations.add("UNEXPECTED " + t.getClass().getSimpleName()));
        nextStart = clock.instant().plus(Duration.ofHours(1));
        return new Outcome(List.copyOf(sim.events()), violations);
    }

    private void pay(SimScheduler sim, SimOrder o, String key) {
        try {
            var result = checkout.confirm(o.orderNo, key, Money.krw(PRICE - o.points), o.points, 0, o.user);
            sim.log("client " + key + " -> order=" + result.orderStatus() + " payment=" + result.paymentStatus());
        } catch (RuntimeException e) {
            String type = e.getClass().getSimpleName();
            if (type.endsWith("OrderException") || type.endsWith("PaymentException") || type.endsWith("PointException")) {
                throw new SimScheduler.ExpectedOutcome(type + " " + codeOf(e));
            }
            throw e;
        }
    }

    private static String codeOf(RuntimeException e) {
        return e instanceof com.beomsu.becommerce.shared.DomainException d ? d.code() : "";
    }

    interface Tick {
        int run();
    }

    private void recurring(SimScheduler sim, String name, Duration every, Tick tick) {
        sim.schedule(every, name, () -> {
            try {
                int n = tick.run();
                if (n > 0) {
                    sim.log(name + " handled=" + n);
                }
            } finally {
                recurring(sim, name, every, tick);
            }
        });
    }

    record SimOrder(String label, String orderNo, long user, long points) {
    }

    // ------------------------------------------------------------------ 불변식

    private List<String> check(SimScheduler sim, List<SimOrder> orders) {
        List<String> v = new ArrayList<>();

        Map<Invariant, Long> counts = integrity.count(Duration.ZERO);
        counts.forEach((inv, n) -> {
            if (n > 0) {
                v.add(inv.name() + "=" + n + " " + integrity.samples(inv, Duration.ZERO, 5));
            }
        });

        Map<String, Integer> liveApprovals = new LinkedHashMap<>();
        for (SimPgClient.Txn txn : pg.truth().values()) {
            String dbStatus = paymentStatus(txn.paymentKey);
            if (txn.state == SimPgClient.State.APPROVED) {
                liveApprovals.merge(txn.orderNo, 1, Integer::sum);
                if (!"DONE".equals(dbStatus)) {
                    v.add("PG_APPROVED_DB_" + dbStatus + " " + txn.paymentKey);
                }
            }
        }
        liveApprovals.forEach((orderNo, n) -> {
            if (n > 1) {
                v.add("DOUBLE_CHARGE " + orderNo + " live=" + n);
            }
        });

        for (SimOrder o : orders) {
            String status = jdbc.queryForObject("SELECT status FROM orders WHERE order_no = ?", String.class, o.orderNo);
            for (Map<String, Object> p : jdbc.queryForList(
                    "SELECT payment_key, status FROM payments WHERE order_no = ?", o.orderNo)) {
                String key = (String) p.get("payment_key");
                String ps = (String) p.get("status");
                SimPgClient.Txn txn = pg.truth().get(key);
                if ("DONE".equals(ps) && (txn == null || txn.state != SimPgClient.State.APPROVED)) {
                    v.add("DB_DONE_PG_" + (txn == null ? "NONE" : txn.state) + " " + key);
                }
                if ("UNKNOWN".equals(ps) || "IN_PROGRESS".equals(ps) || "READY".equals(ps)) {
                    v.add("PAYMENT_NOT_SETTLED " + key + " " + ps);
                }
            }
            if ("PAYMENT_IN_PROGRESS".equals(status)) {
                v.add("ORDER_STUCK " + o.label);
            }
            long active = activePoints(o.orderNo);
            long expected = "PAID".equals(status) ? o.points : 0;
            if (active != expected) {
                v.add("POINT_RESERVATION " + o.label + " status=" + status + " active=" + active + " expected=" + expected);
            }
        }
        sim.log("check violations=" + v.size());
        return v;
    }

    private String paymentStatus(String paymentKey) {
        List<String> s = jdbc.queryForList("SELECT status FROM payments WHERE payment_key = ?", String.class, paymentKey);
        return s.isEmpty() ? "NONE" : String.join("+", s);
    }

    private long activePoints(String orderNo) {
        Long n = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE type WHEN 'USE' THEN amount
                                              WHEN 'RESTORE' THEN -amount
                                              WHEN 'REFUND' THEN -amount ELSE 0 END), 0)
                FROM point_histories WHERE order_no = ?""", Long.class, orderNo);
        return n == null ? 0 : n;
    }
}
