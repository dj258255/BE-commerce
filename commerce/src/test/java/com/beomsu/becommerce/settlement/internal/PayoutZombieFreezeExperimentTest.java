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
 * 지급 소비자를 프로세스째 얼려(SIGSTOP) 좀비를 만든다(#551). {@link PayoutZombieExperimentTest} 의 후속이다.
 *
 * <p>앞 실험은 poll 루프 안에서 {@code Thread.sleep} 으로 멈췄다. 그러면 하트비트 스레드는 살아 있어 소비자는
 * {@code max.poll.interval.ms} 경로로만 쫓겨난다. GC 정지나 {@code docker pause} 처럼 프로세스 전체가 멈추면 하트비트도
 * 멈추고 브로커가 {@code session.timeout.ms} 로 쫓아낸다. 이 실험은 소비자 둘을 별도 JVM 으로 띄우고 좀비 자리에서
 * {@code kill -STOP} 으로 얼린 뒤 {@code kill -CONT} 로 깨운다. poll 제한은 5분으로 둬 세션 경로로만 쫓겨나게 한다.
 *
 * <p>정적 멤버십({@code group.instance.id})도 같은 장치로 잰다. 정적 멤버는 세션 안에 돌아오면 리밸런스가 없다.
 *
 * <p>실행: {@code ./gradlew -p commerce experimentTest --tests '*PayoutZombieFreeze*'}
 */
@Tag("experiment")
@SpringBootTest
class PayoutZombieFreezeExperimentTest {

    /** classic(기본) 또는 consumer(새 그룹 프로토콜 KIP-848, #553). consumer 면 브로커 4.x 와 소비자 JVM 4.4 클라이언트가 필요하다. */
    static final String PROTOCOL = System.getProperty("zb.protocol", "classic");
    static final boolean NEW_PROTOCOL = "consumer".equals(PROTOCOL);
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse(
            System.getProperty("zb.kafka.image", NEW_PROTOCOL ? "apache/kafka:4.4.0" : "apache/kafka:3.9.1")))
            // 새 프로토콜의 세션 · 하트비트 하한은 브로커 기본값이 45초 · 5초라 #551 칸(세션 6초)을 걸 수 없다. 하한만 내린다
            .withEnv("KAFKA_GROUP_CONSUMER_MIN_SESSION_TIMEOUT_MS", "3000")
            .withEnv("KAFKA_GROUP_CONSUMER_MIN_HEARTBEAT_INTERVAL_MS", "500");

    static final int PAYOUTS = Integer.getInteger("zb.payouts", 30);
    static final int ZOMBIES = Integer.getInteger("zb.zombies", 3);
    static final int POLL_INTERVAL_MS = Integer.getInteger("zb.freeze.poll-interval-ms", 300_000);
    static final long LEASE_MS = Long.getLong("zb.lease-ms", 2_000);
    static final String POSITIONS = System.getProperty("zb.positions", "BEFORE_CLAIM,BETWEEN_CHECK_AND_CALL,AFTER_CALL");
    /** 칸: "층:멈춤ms:세션ms:정적멤버십,...". */
    static final String CELLS = System.getProperty("zb.freeze.cells",
            "L0:8000:6000:false,L3:8000:6000:false,L7:8000:6000:false,"
                    + "L0:8000:30000:true,L0:40000:30000:true,L7:40000:30000:true");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "PayoutZombieFreeze");
    }

    static HttpServer server;
    static volatile Run current;

    @BeforeAll
    static void start() throws IOException {
        KAFKA.start();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", PayoutZombieFreezeExperimentTest::handle);
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
        KAFKA.stop();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired Environment env;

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

    final class Run {
        final String layer;
        final String position;
        final long pauseMs;
        final int sessionMs;
        final boolean staticMember;
        final String tag;
        final String topic;
        final FakePayoutApi api = new FakePayoutApi(Long.MAX_VALUE);
        final Set<String> zombieIds = ConcurrentHashMap.newKeySet();
        final Set<String> zombieStarted = ConcurrentHashMap.newKeySet();
        final Set<String> zombieWoke = ConcurrentHashMap.newKeySet();
        final Map<String, String> zombieOwner = new ConcurrentHashMap<>();
        final AtomicInteger frozenVerified = new AtomicInteger();
        final Map<String, AtomicInteger> events = new ConcurrentHashMap<>();
        final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
        volatile String groupConfig = "";

        Run(String layer, String position, long pauseMs, int sessionMs, boolean staticMember, int runNo) {
            this.layer = layer;
            this.position = position;
            this.pauseMs = pauseMs;
            this.sessionMs = sessionMs;
            this.staticMember = staticMember;
            this.tag = "fz-" + layer + "-" + (staticMember ? "s" : "d") + sessionMs + "-" + pauseMs + "-"
                    + position.toLowerCase().replace('_', '-') + "-" + runNo;
            this.topic = "zb.payout." + tag;
        }

        String id(int i) {
            return tag + "-p" + i;
        }

        void touch() {
            lastActivity.set(System.currentTimeMillis());
        }

        int ev(String key) {
            AtomicInteger n = events.get(key);
            return n == null ? 0 : n.get();
        }

        String route(String path, Map<String, String> q) throws Exception {
            switch (path) {
                case "/at" -> {
                    String id = q.get("id");
                    if (!position.equals(q.get("pos")) || !zombieIds.contains(id) || !zombieStarted.add(id)) {
                        return "no";
                    }
                    String pid = q.get("pid");
                    zombieOwner.put(id, q.get("me"));
                    sh("kill", "-STOP", pid);
                    if (sh("ps", "-o", "stat=", "-p", pid).startsWith("T")) {
                        frozenVerified.incrementAndGet(); // 조건이 섰다는 증거: 프로세스 상태가 정지(T)
                    }
                    Thread.sleep(pauseMs);
                    sh("kill", "-CONT", pid);
                    zombieWoke.add(id);
                    touch();
                    return "froze";
                }
                case "/woke" -> {
                    touch();
                    return "ok";
                }
                case "/pay" -> {
                    touch();
                    String t = q.get("token");
                    PayResult res = api.pay(q.get("id"), null, t == null ? null : Long.parseLong(t));
                    return res.name();
                }
                case "/lookup" -> {
                    touch();
                    return Boolean.toString(api.lookup(q.get("id")));
                }
                case "/event" -> {
                    touch();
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
            File log = new File("build/zb-freeze-logs/" + tag + "-" + me + ".log");
            log.getParentFile().mkdirs();
            String cp = System.getProperty("java.class.path");
            if (NEW_PROTOCOL) {
                cp = System.getProperty("zb.k4.classpath");
                if (cp == null) {
                    throw new IllegalStateException("zb.k4.classpath 없음: experimentTest 태스크로 실행해야 소비자 JVM 이 4.4 클라이언트를 쓴다");
                }
            }
            return new ProcessBuilder(java, "-Xmx256m", "-cp", cp,
                    PayoutZombieConsumerMain.class.getName(),
                    KAFKA.getBootstrapServers(), topic, "zb-" + tag, me, layer,
                    env.getProperty("spring.datasource.url"), env.getProperty("spring.datasource.username"),
                    env.getProperty("spring.datasource.password"), apiBase,
                    Integer.toString(POLL_INTERVAL_MS), Long.toString(LEASE_MS), Integer.toString(sessionMs),
                    Boolean.toString(staticMember), PROTOCOL)
                    .redirectErrorStream(true).redirectOutput(log).start();
        }

        /** 새 프로토콜은 세션을 클라이언트가 아닌 그룹 설정으로 건다. 설정이 실제로 들어갔는지 읽어서 확인한다. */
        void setGroupSession() throws Exception {
            String group = "zb-" + tag;
            int hb = Math.max(500, Math.min(3_000, sessionMs / 4));
            var alter = KAFKA.execInContainer("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093",
                    "--alter", "--entity-type", "groups", "--entity-name", group,
                    "--add-config", "consumer.session.timeout.ms=" + sessionMs + ",consumer.heartbeat.interval.ms=" + hb);
            var desc = KAFKA.execInContainer("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093",
                    "--describe", "--entity-type", "groups", "--entity-name", group);
            if (alter.getExitCode() != 0 || !desc.getStdout().contains("consumer.session.timeout.ms=" + sessionMs)) {
                throw new IllegalStateException(tag + " 그룹 세션 설정 실패: " + alter.getStdout() + alter.getStderr() + desc.getStdout());
            }
            groupConfig = desc.getStdout().trim();
        }

        Result execute() throws Exception {
            try (AdminClient admin = AdminClient.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                admin.createTopics(List.of(new NewTopic(topic, 2, (short) 1))).all().get(30, TimeUnit.SECONDS);
            }
            int perWave = PAYOUTS / ZOMBIES;
            for (int z = 0; z < ZOMBIES; z++) {
                zombieIds.add(id(z * perWave + 1));
            }
            if (NEW_PROTOCOL) {
                setGroupSession();
            }
            current = this;
            String apiBase = "http://127.0.0.1:" + server.getAddress().getPort();
            Process a = spawn("A", apiBase);
            Process b = spawn("B", apiBase);
            Map<String, Integer> baseline;
            List<Long> waveMs = new ArrayList<>();
            try {
                long joinDeadline = System.currentTimeMillis() + 60_000;
                while (!(ev("A:assigned") > 0 && ev("B:assigned") > 0)) {
                    if (System.currentTimeMillis() > joinDeadline || !a.isAlive() || !b.isAlive()) {
                        throw new IllegalStateException(tag + " 두 소비자가 파티션을 받지 못함: " + events);
                    }
                    Thread.sleep(100);
                }
                Thread.sleep(1_500); // 처음 합류 리밸런스가 가라앉을 때까지
                baseline = snapshot();
                try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
                    for (int z = 0; z < ZOMBIES; z++) {
                        int from = z * perWave;
                        int to = z == ZOMBIES - 1 ? PAYOUTS : from + perWave;
                        for (int i = from; i < to; i++) {
                            producer.send(new ProducerRecord<>(topic, id(i), "amount=10000"));
                        }
                        producer.flush();
                        long sent = System.currentTimeMillis();
                        long allPaidAt = -1;
                        String zid = id(from + 1);
                        long waveDeadline = sent + pauseMs + 90_000;
                        while (System.currentTimeMillis() < waveDeadline) {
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
                            if (zombieWoke.contains(zid) && paid && System.currentTimeMillis() - lastActivity.get() > 4_000) {
                                break;
                            }
                            Thread.sleep(100);
                        }
                        waveMs.add(allPaidAt < 0 ? -1 : allPaidAt - sent);
                    }
                }
            } finally {
                current = null;
                for (Process p : List.of(a, b)) {
                    p.destroy();
                    if (!p.waitFor(5, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                }
            }
            int doubled = 0;
            int missing = 0;
            for (int i = 0; i < PAYOUTS; i++) {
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
            Map<String, Integer> d = new HashMap<>();
            snapshot().forEach((k, v) -> d.put(k, v - baseline.getOrDefault(k, 0)));
            int rebalanced = 0;
            int errors = 0;
            int commitFail = 0;
            int fenced = 0;
            int lookups = 0;
            int takeEqual = 0;
            int takeHigher = 0;
            for (var e : d.entrySet()) {
                String type = e.getKey().substring(2);
                if (type.equals("revoked") || type.equals("lost")) {
                    rebalanced += e.getValue();
                } else if (type.startsWith("error:")) {
                    errors += e.getValue();
                } else if (type.equals("commitFail")) {
                    commitFail += e.getValue();
                } else if (type.equals("fencedByUs")) {
                    fenced += e.getValue();
                } else if (type.equals("lookupSaved")) {
                    lookups += e.getValue();
                } else if (type.equals("takeEqual")) {
                    takeEqual += e.getValue();
                } else if (type.equals("takeHigher")) {
                    takeHigher += e.getValue();
                }
            }
            return new Result(layer, staticMember, sessionMs, pauseMs, position, zombieWoke.size(), zombieStarted.size(),
                    frozenVerified.get(), rebalanced, d.getOrDefault("A:lost", 0) + d.getOrDefault("B:lost", 0),
                    commitFail, doubled, missing, fenced, lookups, takeHigher, takeEqual, gaps, waveMs, errors);
        }

        Map<String, Integer> snapshot() {
            Map<String, Integer> m = new HashMap<>();
            events.forEach((k, v) -> m.put(k, v.get()));
            return m;
        }
    }

    record Result(String layer, boolean staticMember, int sessionMs, long pauseMs, String position, int woke, int started,
                  int frozenVerified, int rebalanceEvents, int lostEvents, int commitFailures, int doubled, int missing,
                  int fencedByUs, int lookupsSaved, int takeHigher, int takeEqual, List<Long> gapsMs, List<Long> waveMs,
                  int errors) {
        String row() {
            return String.format("| %s | %s | %d | %d | %s | %d/%d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %s | %s | %d |",
                    layer, staticMember ? "정적" : "동적", sessionMs, pauseMs, position, woke, started, frozenVerified,
                    rebalanceEvents, lostEvents, commitFailures, doubled, missing, fencedByUs, lookupsSaved, takeHigher,
                    takeEqual, gapsMs, waveMs, errors);
        }
    }

    @Test
    @DisplayName("프로세스를 얼린 좀비: 층 × 멤버십 × 멈춘 자리마다 이중 지급을 센다")
    void measure() throws Exception {
        jdbc.execute("create table if not exists zb_claim (payout_id varchar(128) primary key, epoch int not null, "
                + "owner varchar(8) not null, lease_until bigint not null, status varchar(16) not null)");
        List<Result> results = new ArrayList<>();
        int runNo = 0;
        for (String cell : CELLS.split(",")) {
            String[] c = cell.trim().split(":");
            for (String p : POSITIONS.split(",")) {
                Run run = new Run(c[0], p.trim(), Long.parseLong(c[1]), Integer.parseInt(c[2]), Boolean.parseBoolean(c[3]),
                        runNo++);
                Result r = run.execute();
                System.out.println("FZ " + r.row());
                if (NEW_PROTOCOL) {
                    System.out.println("FZ 그룹 설정 확인(" + run.tag + "): " + run.groupConfig.replace('\n', ' '));
                }
                results.add(r);
            }
        }
        System.out.printf("FZ 조건: 프로토콜 %s, 브로커 %s, 지급 %d, 좀비 %d, max.poll.interval %dms(세션 경로로만 쫓겨나게), 임대 %dms, 파티션 2, 소비자 2(별도 JVM)%n",
                PROTOCOL, KAFKA.getDockerImageName(), PAYOUTS, ZOMBIES, POLL_INTERVAL_MS, LEASE_MS);
        System.out.println("| 층 | 멤버십 | 세션(ms) | 멈춤(ms) | 멈춘 자리 | 깨어난 좀비 | 정지 확인 | 회수 · 상실 | 상실 | 커밋 실패 | 이중 지급 | 누락 | 우리 쪽 펜싱 | 조회로 막음 | 큰 토큰 인수 | 같은 토큰 인수 | 두 호출 간격(ms) | 물결 완료(ms) | 처리 오류 |");
        System.out.println("|---|---|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|");
        results.forEach(r -> System.out.println(r.row()));
        assertThat(results).allSatisfy(r -> {
            String at = r.layer() + "/" + r.sessionMs() + "/" + r.pauseMs() + "/" + r.position();
            assertThat(r.woke()).as(at + " 깨어난 좀비").isEqualTo(ZOMBIES);
            assertThat(r.frozenVerified()).as(at + " 정지 확인").isEqualTo(ZOMBIES);
            if (r.pauseMs() > r.sessionMs()) {
                assertThat(r.rebalanceEvents()).as(at + " 세션을 넘긴 멈춤은 리밸런스").isPositive();
            } else {
                assertThat(r.rebalanceEvents()).as(at + " 세션 안 멈춤은 리밸런스 없음").isZero();
            }
        });
    }
}
