package com.beomsu.becommerce.settlement.internal;

import com.beomsu.becommerce.settlement.internal.PayoutZombieExperimentTest.FakePayoutApi;
import com.beomsu.becommerce.settlement.internal.PayoutZombieExperimentTest.PayResult;
import com.beomsu.becommerce.testsupport.SharedContainers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 공유 그룹(KIP-932)으로 지급을 소비할 때의 좀비와 처리량(#553).
 *
 * <p>공유 그룹은 레코드를 잠가서 나눠 주고, 잠금이 끝나면 다른 소비자에게 다시 준다. 세대 번호가 없어 펜싱 토큰은
 * 우리 DB 선점 행이 만든다({@code PayoutShareConsumerMain}). 좀비는 별도 JVM 을 SIGSTOP 으로 얼린다(#551 과 같은 장치).
 *
 * <p>공유 소비자는 4.x 클라이언트에만 있어 소비자 JVM 은 {@code zb.k4.classpath}(experimentTest 태스크가 넣음)로 띄운다.
 */
@Tag("experiment")
@SpringBootTest
class PayoutShareGroupExperimentTest {

    static final String SHARE_MAIN = "com.beomsu.becommerce.settlement.internal.PayoutShareConsumerMain";
    static final String GROUP_MAIN = PayoutZombieConsumerMain.class.getName();

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse(
            System.getProperty("zb.kafka.image", "apache/kafka:4.4.0")))
            // 레코드 잠금 하한(기본 15초)을 내려 6초 잠금을 걸 수 있게 한다
            .withEnv("KAFKA_GROUP_SHARE_MIN_RECORD_LOCK_DURATION_MS", "1000")
            // 공유 그룹 상태 토픽(__share_group_state)의 복제 수 기본값은 3이라 브로커 하나에서는 만들어지지 못한다.
            // 이때 소비자는 STABLE 상태로 예외 없이 빈 poll 만 반복하고 오류는 브로커 로그에만 남는다(첫 시험에서 30건 전부 누락)
            .withEnv("KAFKA_SHARE_COORDINATOR_STATE_TOPIC_REPLICATION_FACTOR", "1")
            .withEnv("KAFKA_SHARE_COORDINATOR_STATE_TOPIC_MIN_ISR", "1");

    static final int PAYOUTS = Integer.getInteger("zb.payouts", 30);
    static final int ZOMBIES = Integer.getInteger("zb.zombies", 3);
    static final long LEASE_MS = Long.getLong("zb.lease-ms", 2_000);
    static final String POSITIONS = System.getProperty("zb.positions", "BEFORE_CLAIM,BETWEEN_CHECK_AND_CALL,AFTER_CALL");
    /** 칸: "층:멈춤ms:잠금ms,...". */
    static final String CELLS = System.getProperty("zb.share.cells", "S0:8000:6000,S3:8000:6000,S7:8000:6000,S7:4000:6000");
    /** 좀비 칸 파티션 수. 소비자(2)가 파티션보다 많아야 한 파티션을 둘이 나눠 받아 다른 소비자가 인수할 수 있다. */
    static final int SHARE_PARTITIONS = Integer.getInteger("zb.share.partitions", 1);
    static final int TP_PAYOUTS = Integer.getInteger("zb.tp.payouts", 200);
    static final int TP_CONSUMERS = Integer.getInteger("zb.tp.consumers", 4);
    static final long TP_BANK_MS = Long.getLong("zb.tp.bank-ms", 100);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "PayoutShareGroup");
    }

    static HttpServer server;
    static volatile Run current;
    static String features = "";

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        // 공유 그룹이 켜져 있는지 기능 수준을 읽어 둔다. 꺼져 있으면 켠다(켠 사실도 기록에 남는다)
        var before = kafka("/opt/kafka/bin/kafka-features.sh", "--bootstrap-server", "localhost:9093", "describe");
        String shareLine = before.lines().filter(l -> l.contains("share.version")).findFirst().orElse("share.version 없음");
        if (!shareLine.contains("FinalizedVersionLevel: 1") && !shareLine.matches(".*FinalizedVersionLevel: [1-9].*")) {
            String up = kafka("/opt/kafka/bin/kafka-features.sh", "--bootstrap-server", "localhost:9093", "upgrade",
                    "--feature", "share.version=1");
            features = "켜기 전: " + shareLine.trim() + " / 켬: " + up.trim();
        } else {
            features = "기본으로 켜져 있음: " + shareLine.trim();
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", PayoutShareGroupExperimentTest::handle);
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
        KAFKA.stop();
    }

    static String kafka(String... cmd) throws Exception {
        var r = KAFKA.execInContainer(cmd);
        if (r.getExitCode() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + " 실패: " + r.getStdout() + r.getStderr());
        }
        return r.getStdout();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired Environment env;

    @BeforeEach
    void table() {
        jdbc.execute("create table if not exists zb_claim (payout_id varchar(128) primary key, epoch int not null, "
                + "owner varchar(8) not null, lease_until bigint not null, status varchar(16) not null)");
    }

    static void handle(HttpExchange ex) throws IOException {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String kv : raw.split("&")) {
                int i = kv.indexOf('=');
                q.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        Run r = current;
        String body;
        try {
            body = r == null ? "no" : r.route(ex.getRequestURI().getPath(), q);
        } catch (Exception e) {
            body = "error";
        }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(b);
        }
    }

    static String sh(String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(10, TimeUnit.SECONDS);
        return out;
    }

    static String k4Classpath() {
        String cp = System.getProperty("zb.k4.classpath");
        if (cp == null) {
            throw new IllegalStateException("zb.k4.classpath 없음: experimentTest 태스크로 실행해야 한다");
        }
        return cp;
    }

    /** 실행 한 번: 좀비 칸이면 position 이 있고, 처리량 비교면 position 이 null 이다. */
    final class Run {
        final String mode; // share | group
        final String layer;
        final String position;
        final long pauseMs;
        final int lockMs;
        final long bankMs;
        final int partitions;
        final String tag;
        final String topic;
        final FakePayoutApi api = new FakePayoutApi(Long.MAX_VALUE);
        final Set<String> zombieIds = ConcurrentHashMap.newKeySet();
        final Set<String> zombieStarted = ConcurrentHashMap.newKeySet();
        final Set<String> zombieWoke = ConcurrentHashMap.newKeySet();
        final AtomicInteger frozenVerified = new AtomicInteger();
        final Map<String, AtomicInteger> events = new ConcurrentHashMap<>();
        final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
        volatile String groupConfig = "";

        Run(String mode, String layer, String position, long pauseMs, int lockMs, long bankMs, int partitions, String tag) {
            this.mode = mode;
            this.layer = layer;
            this.position = position;
            this.pauseMs = pauseMs;
            this.lockMs = lockMs;
            this.bankMs = bankMs;
            this.partitions = partitions;
            this.tag = tag;
            this.topic = "zb.share." + tag;
        }

        String id(int i) {
            return tag + "-p" + i;
        }

        int ev(String type) {
            int n = 0;
            for (var e : events.entrySet()) {
                if (e.getKey().endsWith(":" + type)) {
                    n += e.getValue().get();
                }
            }
            return n;
        }

        String route(String path, Map<String, String> q) throws Exception {
            lastActivity.set(System.currentTimeMillis());
            switch (path) {
                case "/at" -> {
                    String id = q.get("id");
                    if (position == null || !position.equals(q.get("pos")) || !zombieIds.contains(id) || !zombieStarted.add(id)) {
                        return "no";
                    }
                    String pid = q.get("pid");
                    sh("kill", "-STOP", pid);
                    if (sh("ps", "-o", "stat=", "-p", pid).startsWith("T")) {
                        frozenVerified.incrementAndGet();
                    }
                    Thread.sleep(pauseMs);
                    sh("kill", "-CONT", pid);
                    zombieWoke.add(id);
                    lastActivity.set(System.currentTimeMillis());
                    return "froze";
                }
                case "/woke" -> {
                    return "ok";
                }
                case "/pay" -> {
                    if (bankMs > 0) {
                        Thread.sleep(bankMs); // 느린 은행 API
                    }
                    String t = q.get("token");
                    PayResult res = api.pay(q.get("id"), null, t == null ? null : Long.parseLong(t));
                    return res.name();
                }
                case "/lookup" -> {
                    return Boolean.toString(api.lookup(q.get("id")));
                }
                case "/event" -> {
                    events.computeIfAbsent(q.get("me") + ":" + q.get("type"), k -> new AtomicInteger())
                            .addAndGet(Integer.parseInt(q.get("n")));
                    return "ok";
                }
                default -> {
                    return "no";
                }
            }
        }

        Process spawn(String me, String apiBase) throws IOException {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            File log = new File("build/zb-share-logs/" + tag + "-" + me + ".log");
            log.getParentFile().mkdirs();
            List<String> cmd = new ArrayList<>(List.of(java, "-Xmx256m", "-cp", k4Classpath()));
            String group = "zb-" + tag;
            String url = env.getProperty("spring.datasource.url");
            String user = env.getProperty("spring.datasource.username");
            String pass = env.getProperty("spring.datasource.password");
            if ("share".equals(mode)) {
                cmd.addAll(List.of(SHARE_MAIN, KAFKA.getBootstrapServers(), topic, group, me, layer, url, user, pass, apiBase,
                        Long.toString(LEASE_MS)));
            } else {
                // 소비자 그룹 대조군: 같은 4.4 클라이언트, 새 프로토콜, 펜싱 L7
                cmd.addAll(List.of(GROUP_MAIN, KAFKA.getBootstrapServers(), topic, group, me, "L7", url, user, pass, apiBase,
                        "300000", Long.toString(LEASE_MS), "45000", "false", "consumer"));
            }
            return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start();
        }

        void configureShareGroup() throws Exception {
            String group = "zb-" + tag;
            kafka("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093", "--alter",
                    "--entity-type", "groups", "--entity-name", group,
                    "--add-config", "share.record.lock.duration.ms=" + lockMs + ",share.auto.offset.reset=earliest");
            groupConfig = kafka("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093", "--describe",
                    "--entity-type", "groups", "--entity-name", group).trim();
            if (!groupConfig.contains("share.record.lock.duration.ms=" + lockMs)) {
                throw new IllegalStateException(tag + " 잠금 설정이 안 들어감: " + groupConfig);
            }
        }

        Result execute(int consumers, int payouts) throws Exception {
            try (AdminClient admin = AdminClient.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1))).all().get(30, TimeUnit.SECONDS);
            }
            int waves = position == null ? 1 : ZOMBIES;
            int perWave = payouts / waves;
            if (position != null) {
                for (int z = 0; z < ZOMBIES; z++) {
                    zombieIds.add(id(z * perWave + 1));
                }
            }
            if ("share".equals(mode)) {
                configureShareGroup();
            }
            current = this;
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            List<Process> procs = new ArrayList<>();
            List<Long> waveMs = new ArrayList<>();
            try {
                for (int c = 0; c < consumers; c++) {
                    procs.add(spawn(String.valueOf((char) ('A' + c)), apiBase));
                }
                long joinDeadline = System.currentTimeMillis() + 60_000;
                String ready = "share".equals(mode) ? "subscribed" : "assigned";
                while (true) {
                    int n = 0;
                    for (int c = 0; c < consumers; c++) {
                        AtomicInteger v = events.get((char) ('A' + c) + ":" + ready);
                        n += v != null && v.get() > 0 ? 1 : 0;
                    }
                    // 소비자 그룹은 파티션이 하나면 한 소비자만 assigned 를 받는다. 처음 하나가 받으면 넘어간다
                    if (("share".equals(mode) && n == consumers) || (!"share".equals(mode) && n >= Math.min(consumers, partitions))) {
                        break;
                    }
                    if (System.currentTimeMillis() > joinDeadline) {
                        throw new IllegalStateException(tag + " 소비자 준비 안 됨: " + events);
                    }
                    Thread.sleep(100);
                }
                Thread.sleep(3_000); // 합류가 가라앉을 때까지(공유 그룹은 배정 콜백이 없다)
                try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
                    for (int w = 0; w < waves; w++) {
                        int from = w * perWave;
                        int to = w == waves - 1 ? payouts : from + perWave;
                        for (int i = from; i < to; i++) {
                            producer.send(new ProducerRecord<>(topic, id(i), "amount=10000"));
                        }
                        producer.flush();
                        long sent = System.currentTimeMillis();
                        long allPaidAt = -1;
                        String zid = id(from + 1);
                        long deadline = sent + pauseMs + 120_000;
                        while (System.currentTimeMillis() < deadline) {
                            boolean paid = true;
                            for (int i = from; i < to; i++) {
                                if (api.paidCount(id(i)) == 0) {
                                    paid = false;
                                    break;
                                }
                            }
                            if (paid && allPaidAt < 0) {
                                allPaidAt = System.currentTimeMillis();
                            }
                            boolean zombieDone = position == null || zombieWoke.contains(zid);
                            if (zombieDone && paid && System.currentTimeMillis() - lastActivity.get() > 4_000) {
                                break;
                            }
                            Thread.sleep(50);
                        }
                        waveMs.add(allPaidAt < 0 ? -1 : allPaidAt - sent);
                    }
                }
            } finally {
                current = null;
                for (Process p : procs) {
                    p.destroy();
                    if (!p.waitFor(5, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                }
            }
            int doubled = 0;
            int missing = 0;
            for (int i = 0; i < payouts; i++) {
                int n = api.paidCount(id(i));
                if (n == 0) {
                    missing++;
                }
                if (n > 1) {
                    doubled++;
                }
            }
            List<Long> gaps = new ArrayList<>();
            for (String z : zombieIds) {
                List<Long> at = api.attemptsOf(z);
                if (at.size() >= 2) {
                    gaps.add(at.get(1) - at.get(0));
                }
            }
            int errors = 0;
            for (var e : events.entrySet()) {
                if (e.getKey().contains(":error:")) {
                    errors += e.getValue().get();
                }
            }
            return new Result(mode, layer, position, pauseMs, lockMs, consumers, partitions, zombieWoke.size(),
                    zombieStarted.size(), frozenVerified.get(), ev("redelivered"), ev("ackFail"), doubled, missing,
                    ev("fencedByUs"), ev("lookupSaved"), ev("takeHigher"), gaps, waveMs, errors);
        }
    }

    record Result(String mode, String layer, String position, long pauseMs, int lockMs, int consumers, int partitions,
                  int woke, int started, int frozenVerified, int redelivered, int ackFail, int doubled, int missing,
                  int fencedByUs, int lookupsSaved, int takeovers, List<Long> gapsMs, List<Long> waveMs, int errors) {
        String zombieRow() {
            return String.format("| %s | %d | %d | %s | %d/%d | %d | %d | %d | %d | %d | %d | %d | %d | %s | %s | %d |",
                    layer, pauseMs, lockMs, position, woke, started, frozenVerified, redelivered, ackFail, doubled, missing,
                    fencedByUs, lookupsSaved, takeovers, gapsMs, waveMs, errors);
        }
    }

    @Test
    @DisplayName("공유 그룹의 좀비: 층 × 멈춤 × 멈춘 자리마다 이중 지급과 늦은 확인 거절을 센다")
    void zombies() throws Exception {
        System.out.println("SG 기능: " + features);
        List<Result> results = new ArrayList<>();
        int runNo = 0;
        for (String cell : CELLS.split(",")) {
            String[] c = cell.trim().split(":");
            for (String p : POSITIONS.split(",")) {
                String pos = p.trim();
                String tag = "sg-" + c[0] + "-" + c[1] + "-" + c[2] + "-" + pos.toLowerCase().replace('_', '-') + "-" + runNo++;
                Run run = new Run("share", c[0], pos, Long.parseLong(c[1]), Integer.parseInt(c[2]), 0, SHARE_PARTITIONS, tag);
                Result r = run.execute(2, PAYOUTS);
                System.out.println("SG " + r.zombieRow());
                if (runNo == 1) {
                    System.out.println("SG 그룹 설정 확인(" + tag + "): " + run.groupConfig.replace('\n', ' '));
                }
                results.add(r);
            }
        }
        System.out.printf("SG 조건: 브로커 %s, 지급 %d, 좀비 %d, DB 임대 %dms, 파티션 %d, 소비자 2(별도 JVM, 4.4 클라이언트, 명시 확인, 한 건씩 획득)%n",
                KAFKA.getDockerImageName(), PAYOUTS, ZOMBIES, LEASE_MS, SHARE_PARTITIONS);
        System.out.println("| 층 | 멈춤(ms) | 잠금(ms) | 멈춘 자리 | 깨어난 좀비 | 정지 확인 | 재배달 | 늦은 확인 거절 | 이중 지급 | 누락 | 우리 쪽 펜싱 | 조회로 막음 | 인수 | 두 호출 간격(ms) | 물결 완료(ms) | 처리 오류 |");
        System.out.println("|---|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|");
        results.forEach(r -> System.out.println(r.zombieRow()));
        assertThat(results).allSatisfy(r -> {
            String at = r.layer() + "/" + r.pauseMs() + "/" + r.position();
            assertThat(r.woke()).as(at + " 깨어난 좀비").isEqualTo(ZOMBIES);
            assertThat(r.frozenVerified()).as(at + " 정지 확인").isEqualTo(ZOMBIES);
            assertThat(r.missing()).as(at + " 누락").isZero();
            if (r.pauseMs() > r.lockMs()) {
                assertThat(r.redelivered()).as(at + " 잠금을 넘긴 멈춤은 재배달").isPositive();
            }
        });
    }

    @Test
    @DisplayName("파티션 하나에 소비자 넷: 소비자 그룹과 공유 그룹의 처리량")
    void throughput() throws Exception {
        List<String> rows = new ArrayList<>();
        int rounds = Integer.getInteger("zb.tp.rounds", 2);
        for (int round = 0; round < rounds; round++) {
            for (String mode : List.of("group", "share")) {
                String tag = "tp-" + mode + "-" + round;
                Run run = new Run(mode, "share".equals(mode) ? "S7" : "L7", null, 0, 30_000, TP_BANK_MS, 1, tag);
                Result r = run.execute(TP_CONSUMERS, TP_PAYOUTS);
                long ms = r.waveMs().get(0);
                double perSec = ms > 0 ? TP_PAYOUTS * 1000.0 / ms : -1;
                String row = String.format("| %d | %s | %d | %d | %d | %.1f | %d | %d | %d |", round + 1,
                        "share".equals(mode) ? "공유 그룹(S7)" : "소비자 그룹(L7, 새 프로토콜)", TP_CONSUMERS, 1, ms, perSec,
                        r.doubled(), r.missing(), r.errors());
                System.out.println("TP " + row);
                rows.add(row);
                assertThat(r.missing()).as(tag + " 누락").isZero();
            }
        }
        System.out.printf("TP 조건: 브로커 %s, 지급 %d, 파티션 1, 소비자 %d(별도 JVM, 4.4 클라이언트), 은행 API %dms%n",
                KAFKA.getDockerImageName(), TP_PAYOUTS, TP_CONSUMERS, TP_BANK_MS);
        System.out.println("| 회차 | 방식 | 소비자 | 파티션 | 전부 지급까지(ms) | 건/s | 이중 지급 | 누락 | 처리 오류 |");
        System.out.println("|---:|---|---:|---:|---:|---:|---:|---:|---:|");
        rows.forEach(System.out::println);
    }
}
