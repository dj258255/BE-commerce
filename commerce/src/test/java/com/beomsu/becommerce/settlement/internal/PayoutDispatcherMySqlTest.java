package com.beomsu.becommerce.settlement.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.beomsu.becommerce.settlement.internal.PayoutBank.BankPayout;
import com.beomsu.becommerce.settlement.internal.PayoutBank.PayoutInstruction;
import com.beomsu.becommerce.settlement.internal.PayoutDispatcher.Outcome;
import com.beomsu.becommerce.testsupport.SharedContainers;

/**
 * 지급 지시 선점 · 넘겨받을 때 조회 · 작은 token 거절을 실 MySQL 에서 고정한다(#559, ADR-094 · ADR-092 L7).
 * Kafka 없이 {@link PayoutDispatcher} 만 부른다. 경로 전체는 {@code PayoutShareDispatchIntegrationTest} 가 본다.
 */
@Tag("integration")
class PayoutDispatcherMySqlTest {

    private static final LocalDate TODAY = LocalDate.of(2099, 6, 1);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private FakePayoutBank bank;

    @BeforeEach
    void setUp() {
        String url = SharedContainers.freshDatabase("payoutdispatch");
        Flyway.configure().dataSource(url, SharedContainers.username(), SharedContainers.password())
                .locations("classpath:db/migration").load().migrate();
        var ds = new DriverManagerDataSource(url, SharedContainers.username(), SharedContainers.password());
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        bank = new FakePayoutBank(0);
    }

    private long settlement(int day, String status) {
        String ref = "PI-T-" + day;
        jdbc.update("""
                INSERT INTO settlements (settlement_date, currency, seller_id, gross_amount, fee_amount, fee_vat_amount,
                  net_amount, item_count, status, payout_date, payout_instruction_reference, created_at)
                VALUES (?, 'KRW', 1, 10000, 270, 27, 9703, 1, ?, ?, ?, NOW())
                """, TODAY.minusDays(day + 10), status, TODAY.minusDays(1), ref);
        return jdbc.queryForObject("SELECT id FROM settlements WHERE payout_instruction_reference = ?", Long.class, ref);
    }

    private PayoutDispatchService service(List<Object> published) {
        return new PayoutDispatchService(jdbc, published::add, 500);
    }

    private PayoutDispatcher dispatcher(PayoutBank b, long leaseMs) {
        return new PayoutDispatcher(jdbc, tx, b, leaseMs, Clock.systemUTC());
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM settlement_payout_dispatch WHERE settlement_id = ?", String.class, id);
    }

    @Test
    @DisplayName("지급일이 된 CREATED 만 한 번 올리고, 올린 건마다 이벤트를 낸다")
    void enqueueOnlyPayableOnce() {
        long a = settlement(1, "CREATED");
        long b = settlement(2, "CREATED");
        settlement(3, "PAYOUT_HELD");
        List<Object> published = new ArrayList<>();

        assertThat(service(published).enqueueDue(TODAY)).isEqualTo(2);
        assertThat(service(published).enqueueDue(TODAY)).as("이미 올린 건은 다시 안 올린다").isZero();
        assertThat(published).extracting(e -> ((PayoutDispatchRequested) e).settlementId()).containsExactly(a, b);
    }

    @Test
    @DisplayName("정상: 선점 token 1 로 지시를 보내고 SENT")
    void sendOnce() {
        long id = settlement(1, "CREATED");
        service(new ArrayList<>()).enqueueDue(TODAY);

        assertThat(dispatcher(bank, 15_000).dispatch(id, "c1")).isEqualTo(Outcome.SENT);
        assertThat(dispatcher(bank, 15_000).dispatch(id, "c2")).as("다시 배달돼도 이미 SENT").isEqualTo(Outcome.ALREADY_SENT);
        assertThat(status(id)).isEqualTo("SENT");
        assertThat(bank.payoutsFor("PI-T-1")).isEqualTo(1);
    }

    @Test
    @DisplayName("결과 모름: 은행이 받고 응답만 잃어도, 다음 시도가 조회로 막아 한 번만 지급")
    void unknownThenLookup() {
        long id = settlement(1, "CREATED");
        service(new ArrayList<>()).enqueueDue(TODAY);
        bank.loseResponseFor("PI-T-1");

        assertThat(dispatcher(bank, 15_000).dispatch(id, "c1")).isEqualTo(Outcome.UNKNOWN);
        assertThat(dispatcher(bank, 15_000).dispatch(id, "c2")).as("넘겨받은 쪽은 조회부터").isEqualTo(Outcome.LOOKUP_FOUND);
        assertThat(bank.payoutsFor("PI-T-1")).isEqualTo(1);
        assertThat(bank.duplicatePayouts()).isZero();
        assertThat(status(id)).isEqualTo("SENT");
    }

    @Test
    @DisplayName("늦게 깨어난 앞 주인: lease 가 지나 넘겨받힌 뒤 은행에 보낸 작은 token 은 거절된다")
    void zombieRejectedByBank() throws Exception {
        long id = settlement(1, "CREATED");
        service(new ArrayList<>()).enqueueDue(TODAY);
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch wake = new CountDownLatch(1);
        // 앞 주인은 우리 쪽 token 검사를 지나 은행 호출 직전에 멈춘다(ADR-092 의 검사와 호출 사이)
        PayoutBank frozen = new PayoutBank() {
            @Override
            public Optional<BankPayout> lookup(String ref) {
                return bank.lookup(ref);
            }

            @Override
            public BankPayout send(PayoutInstruction instruction) {
                inCall.countDown();
                try {
                    wake.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return bank.send(instruction);
            }
        };
        var zombie = CompletableFuture.supplyAsync(() -> dispatcher(frozen, 200).dispatch(id, "zombie"));
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(400); // lease 200ms 가 지난다

        assertThat(dispatcher(bank, 15_000).dispatch(id, "successor")).isEqualTo(Outcome.SENT);
        wake.countDown();

        assertThat(zombie.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.STALE);
        assertThat(bank.staleRejected()).isEqualTo(1);
        assertThat(bank.payoutsFor("PI-T-1")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT fencing_token FROM settlement_payout_dispatch WHERE settlement_id = ?",
                Long.class, id)).isEqualTo(2L);
    }

    @Test
    @DisplayName("lease 가 살아 있으면 다른 consumer 는 손대지 않고 다시 배달을 기다린다")
    void busyWhileLeaseAlive() throws Exception {
        long id = settlement(1, "CREATED");
        service(new ArrayList<>()).enqueueDue(TODAY);
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch wake = new CountDownLatch(1);
        PayoutBank slow = new PayoutBank() {
            @Override
            public Optional<BankPayout> lookup(String ref) {
                return bank.lookup(ref);
            }

            @Override
            public BankPayout send(PayoutInstruction instruction) {
                inCall.countDown();
                try {
                    wake.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return bank.send(instruction);
            }
        };
        var first = CompletableFuture.supplyAsync(() -> dispatcher(slow, 15_000).dispatch(id, "c1"));
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(dispatcher(bank, 15_000).dispatch(id, "c2")).isEqualTo(Outcome.BUSY);
        wake.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.SENT);
        assertThat(bank.payoutsFor("PI-T-1")).isEqualTo(1);
    }

    @Test
    @DisplayName("올린 뒤 보류된 정산은 지시하지 않고 행을 지워, 보류가 풀리면 다시 고르게 한다")
    void heldAfterEnqueue() {
        long id = settlement(1, "CREATED");
        service(new ArrayList<>()).enqueueDue(TODAY);
        jdbc.update("UPDATE settlements SET status = 'PAYOUT_HELD', payout_hold_reason = '심사' WHERE id = ?", id);

        assertThat(dispatcher(bank, 15_000).dispatch(id, "c1")).isEqualTo(Outcome.NOT_PAYABLE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_payout_dispatch WHERE settlement_id = ?",
                Integer.class, id)).isZero();
        assertThat(bank.acceptedCount()).isZero();

        jdbc.update("UPDATE settlements SET status = 'CREATED', payout_hold_reason = NULL WHERE id = ?", id);
        assertThat(service(new ArrayList<>()).enqueueDue(TODAY)).isEqualTo(1);
    }
}
