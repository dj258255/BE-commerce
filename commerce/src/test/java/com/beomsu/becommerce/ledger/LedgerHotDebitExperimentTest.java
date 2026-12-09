package com.beomsu.becommerce.ledger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-088 이 "출금이 있는 계정에는 쓸 수 없음 · 바로 맞는 잔액 읽기 비용은 재지 않음"으로 남긴 두 자리를 잰다(#555).
 *
 * <p>출금(debitShapes): 핫 계정에서 잔고 검사가 있는 출금을 네 모양으로 처리한다. 모든 모양이 받아들인 출금마다 분개를 남긴다.
 * <ul>
 *   <li>COLD: 워커마다 다른 계정(상한 기준선). 조건부 갱신 + 분개 INSERT 한 트랜잭션, 안에서 2ms 작업</li>
 *   <li>HOT: 모든 워커가 한 행에 조건부 갱신(`balance >= ?`). 2ms 작업을 행 잠금을 쥔 채 한다</li>
 *   <li>SPLIT-k: 하위 행 k개 중 무작위 하나에 조건부 갱신. 그 하위 행이 모자라면 거절한다</li>
 *   <li>BATCH: Uber "Building High Throughput Payment Account Processing"(2026-03) 식 직렬 배치 쓰기.
 *       호출자는 자기 2ms 작업을 한 뒤 출금을 큐에 넣고 결과를 기다린다. 배치기 하나가 쌓인 출금을 모아
 *       잔액을 한 번 잠가 읽고 메모리에서 차례로 검사 · 적용한 뒤 분개를 한 번에 넣고 잔액을 한 번 쓴다.
 *       잠금을 쥔 2ms 작업은 배치당 한 번이다(모델링 가정, 문서에 밝힘). 창은 두지 않고 앞 배치가 끝나면 바로 다음을 모은다</li>
 * </ul>
 * 가짜 거절: 거절한 출금 직후 그 계정 전체 잔액(하위 행 합)을 다시 읽어 출금액 이상이면 센다.
 * 출금만 있어 잔액은 줄기만 하므로 나중 합이 충분하면 거절 시점에도 충분했다.
 *
 * <p>읽기(accurateRead): 버퍼 기장(분개 INSERT + 100ms 집계기) 위에서 "스냅샷 + 미반영 분개 합"을 읽는 세 방식을 잰다.
 * 입금만 있으므로 참 잔액은 줄지 않는다. 한 읽기 스레드가 연달아 읽은 값이 줄면 이상으로 센다.
 */
@Tag("measurement")
class LedgerHotDebitExperimentTest {

    private static final int AGGREGATE_INTERVAL_MS = 100;

    // ===================== 출금 =====================

    @Test
    @DisplayName("출금이 있는 핫 계정: 한 행 · 분할 · 직렬 배치의 처리량과 가짜 거절")
    void debitShapes() throws Exception {
        int workers = Integer.getInteger("ledger.hot.debit.workers", 8);
        int ops = Integer.getInteger("ledger.hot.debit.operationsPerWorker", 200);
        int csMs = Integer.getInteger("ledger.hot.debit.criticalSectionMs", 2);
        int rounds = Integer.getInteger("ledger.hot.debit.rounds", 3);
        // 시작 잔액 = 전체 출금액 합 / fill. fill 0.95 면 잔액이 늘 충분(참 거절 0), 1.5 면 끝에 모자람
        String fills = System.getProperty("ledger.hot.debit.fills", "0.95,1.5");
        String shapesProp = System.getProperty("ledger.hot.debit.shapes", "COLD,HOT,SPLIT-4,SPLIT-16,BATCH");

        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
                .withDatabaseName("hotbench").withUsername("bench").withPassword("bench")) {
            mysql.start();
            System.out.printf("DEBIT 조건 | workers=%d ops=%d cs=%dms rounds=%d fills=%s shapes=%s mysql=%s%n",
                    workers, ops, csMs, rounds, fills, shapesProp, scalarString(mysql, "SELECT VERSION()"));
            System.out.println("DEBIT | fill | round | shape | ops | elapsed_ms | tput | p50 | p95 | p99 | accepted | rejected"
                    + " | false_reject | overdraft | balance_ok | lock_waits | batches | batch_avg |");

            for (String fillStr : fills.split(",")) {
                double fill = Double.parseDouble(fillStr);
                Map<String, List<DebitResult>> results = new LinkedHashMap<>();
                for (String s : shapesProp.split(",")) results.put(s, new ArrayList<>());
                for (int round = 1; round <= rounds; round++) {
                    // 회차마다 같은 출금 순서열(워커별 시드 고정)을 모든 모양이 쓴다
                    long[][] amounts = amounts(workers, ops, round);
                    long total = 0;
                    for (long[] a : amounts) for (long x : a) total += x;
                    for (String shape : results.keySet()) {
                        DebitResult r = shape.equals("BATCH")
                                ? debitBatch(mysql, workers, ops, csMs, amounts, total, fill)
                                : debitUpdate(mysql, shape, workers, ops, csMs, amounts, total, fill);
                        results.get(shape).add(r);
                        System.out.printf("DEBIT | %.2f | %d | %s | %d | %d | %.1f | %.0f | %.0f | %.0f | %d | %d | %d | %d | %s | %d | %d | %.1f |%n",
                                fill, round, shape, r.ops, r.elapsedMs, r.tput, r.p50, r.p95, r.p99, r.accepted, r.rejected,
                                r.falseRejects, r.overdraft, r.balanceOk, r.lockWaits, r.batches,
                                r.batches == 0 ? 0.0 : (double) r.ops / r.batches);
                    }
                }
                System.out.printf("%nDEBIT-SUM fill=%.2f (회차별 COLD 대비 비율의 중앙값)%n", fill);
                System.out.println("DEBIT-SUM | fill | shape | tput_vs_cold(med) | tput_vs_cold(min~max) | p95_vs_cold(med) | false_reject(sum) | overdraft(sum) | balance_ok |");
                List<DebitResult> colds = results.get("COLD");
                for (var e : results.entrySet()) {
                    List<Double> t = new ArrayList<>();
                    List<Double> p = new ArrayList<>();
                    long fr = 0, od = 0;
                    boolean ok = true;
                    for (int i = 0; i < e.getValue().size(); i++) {
                        DebitResult r = e.getValue().get(i);
                        DebitResult c = colds.get(i);
                        t.add(100.0 * r.tput / c.tput);
                        p.add(r.p95 / Math.max(1, c.p95));
                        fr += r.falseRejects;
                        od += r.overdraft;
                        ok &= r.balanceOk;
                    }
                    System.out.printf("DEBIT-SUM | %.2f | %s | %.1f%% | %.1f~%.1f%% | %.2fx | %d | %d | %s |%n",
                            fill, e.getKey(), med(t), Collections.min(t), Collections.max(t), med(p), fr, od, ok);
                }
                for (List<DebitResult> list : results.values()) {
                    for (DebitResult r : list) {
                        assertThat(r.overdraft).as("초과 출금 0").isZero();
                        assertThat(r.balanceOk).as("시작 잔액 − 받아들인 출금 합 == 최종 잔액 == 분개 합 역산").isTrue();
                        assertThat(r.accepted + r.rejected).isEqualTo(r.ops);
                    }
                }
            }
        }
    }

    private static long[][] amounts(int workers, int ops, int round) {
        long[][] a = new long[workers][ops];
        for (int w = 0; w < workers; w++) {
            Random rnd = new Random(round * 1_000L + w);
            for (int i = 0; i < ops; i++) a[w][i] = 1 + rnd.nextInt(10);
        }
        return a;
    }

    private static DebitResult debitUpdate(MySQLContainer<?> mysql, String shape, int workers, int ops, int csMs,
                                           long[][] amounts, long total, double fill) throws Exception {
        int splits = shape.startsWith("SPLIT-") ? Integer.parseInt(shape.substring(6)) : 0;
        long start = (long) Math.ceil(total / fill);
        resetDebitSchema(mysql, shape, workers, splits, start, amounts);
        long[] lockBefore = lockStatus(mysql);
        ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
        AtomicLong accepted = new AtomicLong(), rejected = new AtomicLong(), falseRejects = new AtomicLong();
        long elapsed = runWorkers(workers, (w, ready, go) -> {
            Random pick = new Random(7_000L + w);
            try (Connection c = connection(mysql);
                 Connection probe = connection(mysql);
                 PreparedStatement upd = c.prepareStatement(
                         "UPDATE hot_account SET balance = balance - ? WHERE account_id = ? AND balance >= ?");
                 PreparedStatement jr = c.prepareStatement(
                         "INSERT INTO hot_debit_journal(account_id, amount) VALUES (?, ?)");
                 PreparedStatement sum = probe.prepareStatement(
                         "SELECT COALESCE(SUM(balance),0) FROM hot_account WHERE account_id LIKE ?");
                 Statement sleep = c.createStatement()) {
                c.setAutoCommit(false);
                ready.countDown();
                go.await();
                for (int i = 0; i < ops; i++) {
                    long amt = amounts[w][i];
                    String acct = switch (shape) {
                        case "COLD" -> "COLD-" + w;
                        case "HOT" -> "HOT";
                        default -> "HOT-" + pick.nextInt(splits);
                    };
                    long t0 = System.nanoTime();
                    upd.setLong(1, amt);
                    upd.setString(2, acct);
                    upd.setLong(3, amt);
                    boolean ok = upd.executeUpdate() == 1;
                    if (ok) {
                        jr.setString(1, acct);
                        jr.setLong(2, amt);
                        jr.executeUpdate();
                    }
                    sleep.execute("SELECT SLEEP(" + (csMs / 1000.0) + ")");
                    c.commit();
                    lat.add((System.nanoTime() - t0) / 1_000_000L);
                    if (ok) {
                        accepted.incrementAndGet();
                    } else {
                        rejected.incrementAndGet();
                        String like = switch (shape) {
                            case "COLD" -> "COLD-" + w;
                            case "HOT" -> "HOT";
                            default -> "HOT-%";
                        };
                        sum.setString(1, like);
                        try (ResultSet rs = sum.executeQuery()) {
                            rs.next();
                            if (rs.getLong(1) >= amt) falseRejects.incrementAndGet();
                        }
                    }
                }
            }
        });
        long[] lockAfter = lockStatus(mysql);
        return finishDebit(mysql, shape, workers, splits, start, amounts, lat, elapsed, accepted.get(), rejected.get(),
                falseRejects.get(), lockAfter[0] - lockBefore[0], 0);
    }

    private record DebitReq(long amount, long enqueuedNs, CompletableFuture<Boolean> done) {
    }

    private static DebitResult debitBatch(MySQLContainer<?> mysql, int workers, int ops, int csMs,
                                          long[][] amounts, long total, double fill) throws Exception {
        long start = (long) Math.ceil(total / fill);
        resetDebitSchema(mysql, "BATCH", workers, 0, start, amounts);
        long[] lockBefore = lockStatus(mysql);
        BlockingQueue<DebitReq> queue = new LinkedBlockingQueue<>();
        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicLong batches = new AtomicLong();
        AtomicLong falseRejects = new AtomicLong();
        List<Throwable> batcherError = Collections.synchronizedList(new ArrayList<>());

        Thread batcher = new Thread(() -> {
            try (Connection c = connection(mysql);
                 PreparedStatement read = c.prepareStatement(
                         "SELECT balance FROM hot_account WHERE account_id = 'HOT' FOR UPDATE");
                 PreparedStatement write = c.prepareStatement(
                         "UPDATE hot_account SET balance = ? WHERE account_id = 'HOT'");
                 Statement st = c.createStatement()) {
                c.setAutoCommit(false);
                List<DebitReq> batch = new ArrayList<>();
                while (true) {
                    DebitReq first = queue.poll(50, TimeUnit.MILLISECONDS);
                    if (first == null) {
                        if (writersDone.get() && queue.isEmpty()) return;
                        continue;
                    }
                    batch.clear();
                    batch.add(first);
                    queue.drainTo(batch);
                    long bal;
                    try (ResultSet rs = read.executeQuery()) {
                        rs.next();
                        bal = rs.getLong(1);
                    }
                    boolean[] ok = new boolean[batch.size()];
                    StringBuilder ins = new StringBuilder();
                    for (int i = 0; i < batch.size(); i++) {
                        long amt = batch.get(i).amount();
                        if (bal >= amt) {
                            bal -= amt;
                            ok[i] = true;
                            ins.append(ins.isEmpty() ? "" : ",").append("('HOT',").append(amt).append(')');
                        }
                    }
                    if (!ins.isEmpty()) {
                        st.executeUpdate("INSERT INTO hot_debit_journal(account_id, amount) VALUES " + ins);
                    }
                    write.setLong(1, bal);
                    write.executeUpdate();
                    st.execute("SELECT SLEEP(" + (csMs / 1000.0) + ")");
                    c.commit();
                    batches.incrementAndGet();
                    for (int i = 0; i < batch.size(); i++) {
                        // 거절은 커밋된 잔액이 그 출금액보다 작을 때만 난다. 배치 뒤 잔액(bal)으로 가짜 거절을 같은 정의로 센다
                        if (!ok[i] && bal >= batch.get(i).amount()) falseRejects.incrementAndGet();
                        batch.get(i).done().complete(ok[i]);
                    }
                }
            } catch (Throwable e) {
                batcherError.add(e);
                DebitReq r;
                while ((r = queue.poll()) != null) r.done().completeExceptionally(e);
            }
        }, "debit-batcher");
        batcher.start();

        ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
        AtomicLong accepted = new AtomicLong(), rejected = new AtomicLong();
        long elapsed;
        try {
            elapsed = runWorkers(workers, (w, ready, go) -> {
                try (Connection c = connection(mysql); Statement sleep = c.createStatement()) {
                    c.setAutoCommit(false);
                    ready.countDown();
                    go.await();
                    for (int i = 0; i < ops; i++) {
                        long t0 = System.nanoTime();
                        // 호출자 자신의 트랜잭션 작업(핫 행 잠금 밖)
                        sleep.execute("SELECT SLEEP(" + (csMs / 1000.0) + ")");
                        c.commit();
                        DebitReq req = new DebitReq(amounts[w][i], System.nanoTime(), new CompletableFuture<>());
                        queue.add(req);
                        boolean ok = req.done().get(60, TimeUnit.SECONDS);
                        lat.add((System.nanoTime() - t0) / 1_000_000L);
                        if (ok) accepted.incrementAndGet();
                        else rejected.incrementAndGet();
                    }
                }
            });
        } finally {
            writersDone.set(true);
            batcher.join(60_000);
        }
        assertThat(batcherError).as("배치기 오류 없음").isEmpty();
        long[] lockAfter = lockStatus(mysql);
        return finishDebit(mysql, "BATCH", workers, 0, start, amounts, lat, elapsed, accepted.get(), rejected.get(),
                falseRejects.get(), lockAfter[0] - lockBefore[0], batches.get());
    }

    private static DebitResult finishDebit(MySQLContainer<?> mysql, String shape, int workers, int splits, long start,
                                           long[][] amounts, ConcurrentLinkedQueue<Long> lat, long elapsed,
                                           long accepted, long rejected, long falseRejects, long lockWaits,
                                           long batches) throws SQLException {
        String like = shape.equals("COLD") ? "COLD-%" : shape.startsWith("SPLIT-") ? "HOT-%" : "HOT";
        long finalBal = scalar(mysql, "SELECT COALESCE(SUM(balance),0) FROM hot_account WHERE account_id LIKE '" + like + "'");
        long journal = scalar(mysql, "SELECT COALESCE(SUM(amount),0) FROM hot_debit_journal");
        long overdraft = scalar(mysql, "SELECT COUNT(*) FROM hot_account WHERE balance < 0");
        long startTotal = shape.equals("COLD") ? coldStart(amounts, start, workers) : start;
        boolean ok = startTotal - journal == finalBal;
        List<Long> s = new ArrayList<>(lat);
        Collections.sort(s);
        int n = s.size();
        return new DebitResult(n, elapsed, n * 1000.0 / Math.max(1, elapsed), pct(s, .5), pct(s, .95), pct(s, .99),
                accepted, rejected, falseRejects, overdraft, ok, lockWaits, batches);
    }

    private static long coldStart(long[][] amounts, long start, int workers) {
        // COLD 는 워커마다 자기 계정. 각 계정 시작 잔액 = 그 워커 출금 합 / fill 비율과 같게(아래 reset 과 같은 식)
        long total = 0;
        for (long[] a : amounts) for (long x : a) total += x;
        double fill = (double) total / start;
        long sum = 0;
        for (int w = 0; w < workers; w++) {
            long t = 0;
            for (long x : amounts[w]) t += x;
            sum += (long) Math.ceil(t / fill);
        }
        return sum;
    }

    private static void resetDebitSchema(MySQLContainer<?> mysql, String shape, int workers, int splits, long start,
                                         long[][] amounts) throws SQLException {
        try (Connection c = connection(mysql); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS hot_account");
            s.execute("DROP TABLE IF EXISTS hot_debit_journal");
            // CHECK 는 안전망. 조건부 갱신이 맞으면 한 번도 걸리지 않아야 하고, 걸리면 워커가 예외로 실패한다
            s.execute("CREATE TABLE hot_account (account_id VARCHAR(64) PRIMARY KEY, balance BIGINT NOT NULL,"
                    + " CONSTRAINT chk_nonneg CHECK (balance >= 0)) ENGINE=InnoDB");
            s.execute("CREATE TABLE hot_debit_journal (id BIGINT AUTO_INCREMENT PRIMARY KEY, account_id VARCHAR(64) NOT NULL,"
                    + " amount BIGINT NOT NULL) ENGINE=InnoDB");
            if (shape.equals("COLD")) {
                long total = 0;
                for (long[] a : amounts) for (long x : a) total += x;
                double fill = (double) total / start;
                for (int w = 0; w < workers; w++) {
                    long t = 0;
                    for (long x : amounts[w]) t += x;
                    s.execute("INSERT INTO hot_account VALUES ('COLD-" + w + "', " + (long) Math.ceil(t / fill) + ")");
                }
            } else if (splits > 0) {
                // 시작 잔액을 하위 행에 고르게 나눈다(나머지는 앞 행부터 1씩)
                for (int i = 0; i < splits; i++) {
                    long part = start / splits + (i < start % splits ? 1 : 0);
                    s.execute("INSERT INTO hot_account VALUES ('HOT-" + i + "', " + part + ")");
                }
            } else {
                s.execute("INSERT INTO hot_account VALUES ('HOT', " + start + ")");
            }
        }
    }

    private record DebitResult(int ops, long elapsedMs, double tput, double p50, double p95, double p99,
                               long accepted, long rejected, long falseRejects, long overdraft, boolean balanceOk,
                               long lockWaits, long batches) {
    }

    // ===================== 바로 맞는 잔액 읽기 =====================

    @Test
    @DisplayName("버퍼 기장 위의 바로 맞는 잔액 읽기: 따로 읽기 두 순서와 한 스냅샷 읽기")
    void accurateRead() throws Exception {
        int workers = Integer.getInteger("ledger.hot.read.workers", 8);
        int ops = Integer.getInteger("ledger.hot.read.operationsPerWorker", 300);
        int csMs = Integer.getInteger("ledger.hot.read.criticalSectionMs", 2);
        int rounds = Integer.getInteger("ledger.hot.read.rounds", 3);
        String modes = System.getProperty("ledger.hot.read.modes", "SNAPSHOT_ONLY,SEP_SNAP_FIRST,SEP_PENDING_FIRST,CONSISTENT");

        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
                .withDatabaseName("hotbench").withUsername("bench").withPassword("bench")) {
            mysql.start();
            System.out.printf("READ 조건 | workers=%d ops=%d cs=%dms rounds=%d 집계 주기=%dms mysql=%s 격리=%s%n",
                    workers, ops, csMs, rounds, AGGREGATE_INTERVAL_MS, scalarString(mysql, "SELECT VERSION()"),
                    scalarString(mysql, "SELECT @@transaction_isolation"));
            System.out.println("READ | round | mode | reads | decreases | max_drop | under | over | read_p50_us | read_p95_us | pending_p95 | behind_true_p95 | final_ok |");
            Map<String, long[]> sum = new LinkedHashMap<>();
            for (int round = 1; round <= rounds; round++) {
                for (String mode : modes.split(",")) {
                    ReadResult r = readUnderBuffer(mysql, mode, workers, ops, csMs);
                    System.out.printf("READ | %d | %s | %d | %d | %d | %d | %d | %.0f | %.0f | %d | %d | %s |%n",
                            round, mode, r.reads, r.decreases, r.maxDrop, r.under, r.over, r.p50us, r.p95us, r.pendingP95, r.behindP95, r.finalOk);
                    long[] acc = sum.computeIfAbsent(mode, k -> new long[5]);
                    acc[0] += r.reads;
                    acc[1] += r.decreases;
                    acc[2] = Math.max(acc[2], r.maxDrop);
                    acc[3] += r.under;
                    acc[4] += r.over;
                    assertThat(r.finalOk).as("쓰기가 끝난 뒤 읽은 잔액 == 입금 건수").isTrue();
                }
            }
            System.out.println("READ-SUM | mode | reads | decreases | max_drop | under | over |");
            sum.forEach((m, a) -> System.out.printf("READ-SUM | %s | %d | %d | %d | %d | %d |%n", m, a[0], a[1], a[2], a[3], a[4]));
        }
    }

    private static ReadResult readUnderBuffer(MySQLContainer<?> mysql, String mode, int workers, int ops, int csMs)
            throws Exception {
        try (Connection c = connection(mysql); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS hot_entity");
            s.execute("DROP TABLE IF EXISTS hot_journal");
            s.execute("CREATE TABLE hot_entity (account_id VARCHAR(64) PRIMARY KEY, balance BIGINT NOT NULL) ENGINE=InnoDB");
            s.execute("CREATE TABLE hot_journal (id BIGINT AUTO_INCREMENT PRIMARY KEY, account_id VARCHAR(64) NOT NULL, "
                    + "amount BIGINT NOT NULL, applied TINYINT NOT NULL DEFAULT 0, KEY idx_applied (applied, id)) ENGINE=InnoDB");
            s.execute("INSERT INTO hot_entity VALUES ('HOT', 0)");
        }
        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicBoolean readerStop = new AtomicBoolean(false);
        AtomicLong committedInserts = new AtomicLong();
        AtomicLong startedInserts = new AtomicLong();
        Thread aggregator = new Thread(() -> {
            try (Connection c = connection(mysql)) {
                c.setAutoCommit(false);
                while (true) {
                    int applied = aggregateOnce(c);
                    if (writersDone.get() && applied == 0) return;
                    Thread.sleep(AGGREGATE_INTERVAL_MS);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "read-aggregator");

        List<Long> readNs = Collections.synchronizedList(new ArrayList<>());
        List<Long> pendings = Collections.synchronizedList(new ArrayList<>());
        List<Long> behinds = Collections.synchronizedList(new ArrayList<>());
        long[] dec = new long[4]; // 줄어듦 횟수, 최대 낙폭, 덜 셈(하한 위반), 더 셈(상한 위반)
        Thread reader = new Thread(() -> {
            try (Connection c = connection(mysql);
                 PreparedStatement snap = c.prepareStatement("SELECT balance FROM hot_entity WHERE account_id = 'HOT'");
                 PreparedStatement pend = c.prepareStatement(
                         "SELECT COALESCE(SUM(amount),0), COUNT(*) FROM hot_journal WHERE applied = 0");
                 Statement st = c.createStatement()) {
                long prev = Long.MIN_VALUE;
                while (!readerStop.get()) {
                    long trueLow = committedInserts.get();
                    long t0 = System.nanoTime();
                    long snapV = 0, pendV = 0, pendN = 0;
                    switch (mode) {
                        case "SNAPSHOT_ONLY" -> {
                            c.setAutoCommit(true);
                            snapV = one(snap);
                        }
                        case "SEP_SNAP_FIRST" -> {
                            c.setAutoCommit(true);
                            snapV = one(snap);
                            long[] p = two(pend);
                            pendV = p[0];
                            pendN = p[1];
                        }
                        case "SEP_PENDING_FIRST" -> {
                            c.setAutoCommit(true);
                            long[] p = two(pend);
                            pendV = p[0];
                            pendN = p[1];
                            snapV = one(snap);
                        }
                        case "CONSISTENT" -> {
                            c.setAutoCommit(false);
                            st.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
                            snapV = one(snap);
                            long[] p = two(pend);
                            pendV = p[0];
                            pendN = p[1];
                            c.commit();
                        }
                        default -> throw new IllegalArgumentException(mode);
                    }
                    readNs.add(System.nanoTime() - t0);
                    long trueHigh = startedInserts.get();
                    long v = snapV + pendV;
                    if (!mode.equals("SNAPSHOT_ONLY")) {
                        if (v < trueLow) dec[2]++;
                        if (v > trueHigh) dec[3]++;
                    }
                    pendings.add(pendN);
                    // 읽기 시작 전에 커밋이 확인된 입금 수보다 얼마나 뒤인가(음수면 0). 하한 기준이라 근사
                    behinds.add(Math.max(0, trueLow - v));
                    if (prev != Long.MIN_VALUE && v < prev) {
                        dec[0]++;
                        dec[1] = Math.max(dec[1], prev - v);
                    }
                    prev = v;
                    Thread.sleep(2);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "accurate-reader");

        aggregator.start();
        reader.start();
        try {
            runWorkers(workers, (w, ready, go) -> {
                try (Connection c = connection(mysql);
                     PreparedStatement ins = c.prepareStatement(
                             "INSERT INTO hot_journal(account_id, amount) VALUES ('HOT', 1)");
                     Statement sleep = c.createStatement()) {
                    c.setAutoCommit(false);
                    ready.countDown();
                    go.await();
                    for (int i = 0; i < ops; i++) {
                        startedInserts.incrementAndGet();
                        ins.executeUpdate();
                        sleep.execute("SELECT SLEEP(" + (csMs / 1000.0) + ")");
                        c.commit();
                        committedInserts.incrementAndGet();
                    }
                }
            });
        } finally {
            writersDone.set(true);
            aggregator.join(60_000);
            readerStop.set(true);
            reader.join(10_000);
        }
        long expected = (long) workers * ops;
        long fin = scalar(mysql, "SELECT balance FROM hot_entity WHERE account_id = 'HOT'")
                + scalar(mysql, "SELECT COALESCE(SUM(amount),0) FROM hot_journal WHERE applied = 0");
        List<Long> ns = new ArrayList<>(readNs);
        Collections.sort(ns);
        List<Long> pd = new ArrayList<>(pendings);
        Collections.sort(pd);
        List<Long> bh = new ArrayList<>(behinds);
        Collections.sort(bh);
        return new ReadResult(ns.size(), dec[0], dec[1], dec[2], dec[3], pct(ns, .5) / 1000.0, pct(ns, .95) / 1000.0,
                (long) pct(pd, .95), (long) pct(bh, .95), fin == expected);
    }

    private static long one(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long[] two(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new long[]{rs.getLong(1), rs.getLong(2)};
        }
    }

    /** ADR-088 의 집계기와 같다: 비잠금 읽기로 고르고 읽은 행만 PK 로 표시한 뒤 잔액에 더하고 한 트랜잭션으로 커밋. */
    private static int aggregateOnce(Connection c) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM hot_journal WHERE applied = 0 ORDER BY id LIMIT 5000");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        if (ids.isEmpty()) {
            c.commit();
            return 0;
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) in.append(i == 0 ? "" : ",").append(ids.get(i));
        int marked;
        try (Statement s = c.createStatement()) {
            marked = s.executeUpdate("UPDATE hot_journal FORCE INDEX (PRIMARY) SET applied = 1 WHERE id IN (" + in + ")");
            s.executeUpdate("UPDATE hot_entity SET balance = balance + " + marked + " WHERE account_id = 'HOT'");
        }
        c.commit();
        return marked;
    }

    private record ReadResult(int reads, long decreases, long maxDrop, long under, long over, double p50us, double p95us, long pendingP95,
                              long behindP95, boolean finalOk) {
    }

    // ===================== 공통 =====================

    @FunctionalInterface
    private interface WorkerBody {
        void run(int workerId, CountDownLatch ready, CountDownLatch start) throws Exception;
    }

    private static long runWorkers(int workers, WorkerBody body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < workers; w++) {
                int id = w;
                futures.add(pool.submit(() -> {
                    body.run(id, ready, start);
                    return null;
                }));
            }
            ready.await();
            long t0 = System.nanoTime();
            start.countDown();
            for (Future<?> f : futures) f.get();
            return (System.nanoTime() - t0) / 1_000_000L;
        } finally {
            pool.shutdownNow();
        }
    }

    private static double med(List<Double> xs) {
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(s.size() / 2);
    }

    private static double pct(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return 0;
        return sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
    }

    private static long[] lockStatus(MySQLContainer<?> mysql) throws SQLException {
        try (Connection c = connection(mysql);
             PreparedStatement ps = c.prepareStatement("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new long[]{rs.getLong(2)};
        }
    }

    private static long scalar(MySQLContainer<?> mysql, String sql) throws SQLException {
        try (Connection c = connection(mysql); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String scalarString(MySQLContainer<?> mysql, String sql) throws SQLException {
        try (Connection c = connection(mysql); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static Connection connection(MySQLContainer<?> mysql) throws SQLException {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }
}
