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
import java.nio.file.Files;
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
            .withEnv("KAFKA_SHARE_COORDINATOR_STATE_TOPIC_MIN_ISR", "1")
            // 리밸런스 연타 실험(#555)에서 새 프로토콜 세션을 6초로 걸 수 있게 브로커 하한을 내린다
            .withEnv("KAFKA_GROUP_CONSUMER_MIN_SESSION_TIMEOUT_MS", "3000")
            .withEnv("KAFKA_GROUP_CONSUMER_MIN_HEARTBEAT_INTERVAL_MS", "500");

    /** 빈 시간 원인 실험: 브로커 JMX 를 고정 포트로 열어 테스트 JVM 이 ms 안에 읽게 한다. 0 이면 열지 않는다 */
    static final int JMX_PORT = Integer.getInteger("zb.jmx.port", 0);

    static {
        if (JMX_PORT > 0) {
            KAFKA.withEnv("KAFKA_JMX_PORT", String.valueOf(JMX_PORT))
                    .withEnv("KAFKA_JMX_HOSTNAME", "127.0.0.1")
                    .withCreateContainerCmdModifier(cmd -> {
                        com.github.dockerjava.api.model.ExposedPort ep = com.github.dockerjava.api.model.ExposedPort.tcp(JMX_PORT);
                        List<com.github.dockerjava.api.model.ExposedPort> eps = new ArrayList<>(List.of(cmd.getExposedPorts()));
                        eps.add(ep);
                        cmd.withExposedPorts(eps);
                        cmd.getHostConfig().getPortBindings().bind(ep, com.github.dockerjava.api.model.Ports.Binding.bindPort(JMX_PORT));
                    });
        }
    }

    static javax.management.MBeanServerConnection jmxConn;

    /** 브로커 지표 한 장. 히스토그램은 Count 와 Mean, 미터는 Count. 이름이 여럿 잡히면(버전 태그 등) Count 는 더하고 Mean 은 Count 가중 */
    static Map<String, double[]> jmx(String group) throws Exception {
        if (jmxConn == null) {
            jmxConn = javax.management.remote.JMXConnectorFactory.connect(new javax.management.remote.JMXServiceURL(
                    "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + JMX_PORT + "/jmxrmi")).getMBeanServerConnection();
        }
        Map<String, String> q = new java.util.LinkedHashMap<>();
        q.put("fetchReq", "kafka.network:type=RequestMetrics,name=RequestsPerSec,request=ShareFetch,*");
        q.put("fetchTotal", "kafka.network:type=RequestMetrics,name=TotalTimeMs,request=ShareFetch");
        q.put("fetchRemote", "kafka.network:type=RequestMetrics,name=RemoteTimeMs,request=ShareFetch");
        q.put("fetchLocal", "kafka.network:type=RequestMetrics,name=LocalTimeMs,request=ShareFetch");
        q.put("ackTotal", "kafka.network:type=RequestMetrics,name=TotalTimeMs,request=ShareAcknowledge");
        q.put("expires", "kafka.server:type=DelayedShareFetchMetrics,name=ExpiresPerSec");
        q.put("fetchLock", "kafka.server:type=SharePartitionMetrics,name=FetchLockTimeMs,group=" + group + ",*");
        q.put("acquire", "kafka.server:type=ShareGroupMetrics,name=TopicPartitionsAcquireTimeMs,group=" + group);
        Map<String, double[]> out = new java.util.LinkedHashMap<>();
        for (var e : q.entrySet()) {
            double count = 0, sum = 0;
            for (javax.management.ObjectName on : jmxConn.queryNames(new javax.management.ObjectName(e.getValue()), null)) {
                double c = ((Number) jmxConn.getAttribute(on, "Count")).doubleValue();
                double mean = 0;
                try {
                    mean = ((Number) jmxConn.getAttribute(on, "Mean")).doubleValue();
                } catch (javax.management.AttributeNotFoundException ignored) {
                    // 미터는 Mean 이 없다
                }
                count += c;
                sum += c * mean;
            }
            out.put(e.getKey(), new double[]{count, sum});
        }
        return out;
    }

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
        String ackMode = "SYNC1"; // 공유 그룹 확인 방식(#555)
        String fetchWait; // null 이 아니면 소비자에 fetch.max.wait.ms 로 넘긴다
        volatile Map<String, double[]> jmxPre;
        boolean waitAssigned; // true 면 생산 전에 모든 공유 소비자 로그에 배정이 찍힐 때까지 기다린다(#557, 결과를 본 뒤 더함)
        volatile long sentAt;
        volatile long assignedAfterMs = -1; // 첫 소비자를 띄운 뒤 모두 배정받기까지
        volatile Map<String, double[]> jmxPost;
        long churnEveryMs = 0; // 0이 아니면 소비자를 계속 띄웠다 죽인다(#555 리밸런스 연타)
        volatile boolean stopChurn;
        final AtomicInteger churnSpawned = new AtomicInteger();
        final AtomicInteger churnKilledHard = new AtomicInteger();
        final AtomicInteger churnKilledSoft = new AtomicInteger();
        final List<String> churnNames = java.util.Collections.synchronizedList(new ArrayList<>());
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
            List<String> cmd = new ArrayList<>(List.of(java, "-Xmx256m", "-Dorg.slf4j.simpleLogger.showDateTime=true",
                    "-Dorg.slf4j.simpleLogger.dateTimeFormat=HH:mm:ss.SSS"));
            if (fetchWait != null) {
                cmd.add("-Dzb.fetch.max.wait.ms=" + fetchWait);
            }
            cmd.addAll(List.of("-cp", k4Classpath()));
            String group = "zb-" + tag;
            String url = env.getProperty("spring.datasource.url");
            String user = env.getProperty("spring.datasource.username");
            String pass = env.getProperty("spring.datasource.password");
            if ("share".equals(mode)) {
                cmd.addAll(List.of(SHARE_MAIN, KAFKA.getBootstrapServers(), topic, group, me, layer, url, user, pass, apiBase,
                        Long.toString(LEASE_MS), ackMode));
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
            if (churnEveryMs > 0) {
                String group = "zb-" + tag;
                kafka("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093", "--alter",
                        "--entity-type", "groups", "--entity-name", group,
                        "--add-config", "consumer.session.timeout.ms=6000,consumer.heartbeat.interval.ms=1000");
                groupConfig = kafka("/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9093", "--describe",
                        "--entity-type", "groups", "--entity-name", group).trim();
                if (!groupConfig.contains("consumer.session.timeout.ms=6000")) {
                    throw new IllegalStateException(tag + " 세션 설정이 안 들어감: " + groupConfig);
                }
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
                long spawnedAt = System.currentTimeMillis();
                // 합류가 가라앉을 때까지(공유 그룹은 배정 콜백이 없다).
                // 주의(#557): 공유 소비자는 첫 heartbeat에서 빈 배정을 받고 5초 뒤 heartbeat에서 파티션을 받는다.
                // 3초만 기다리면 생산 뒤 약 2초가 처리량에 들어간다. 처리량을 비교할 때는 waitAssigned 를 켠다(shareStart)
                Thread.sleep(3_000);
                if (waitAssigned && "share".equals(mode)) {
                    // 공유 소비자에는 배정 콜백이 없어 소비자 로그의 재조정 줄로 본다
                    java.util.regex.Pattern assigned = java.util.regex.Pattern.compile("Assigned partitions:\\s+\\[" + java.util.regex.Pattern.quote(topic));
                    long deadline = System.currentTimeMillis() + 60_000;
                    while (true) {
                        int ok = 0;
                        for (int c = 0; c < consumers; c++) {
                            Path log = Path.of("build/zb-share-logs/" + tag + "-" + (char) ('A' + c) + ".log");
                            if (Files.exists(log) && assigned.matcher(Files.readString(log)).find()) {
                                ok++;
                            }
                        }
                        if (ok == consumers) {
                            assignedAfterMs = System.currentTimeMillis() - spawnedAt + 3_000;
                            break;
                        }
                        if (System.currentTimeMillis() > deadline) {
                            throw new IllegalStateException(tag + " 배정 안 됨 " + ok + "/" + consumers);
                        }
                        Thread.sleep(100);
                    }
                }
                Thread churner = null;
                if (churnEveryMs > 0) {
                    churner = new Thread(() -> {
                        java.util.Random rnd = new java.util.Random(tag.hashCode());
                        int k = 0;
                        while (!stopChurn) {
                            String name = "X" + (k++);
                            try {
                                Process extra = spawn(name, apiBase);
                                churnSpawned.incrementAndGet();
                                churnNames.add(name);
                                long life = churnEveryMs + rnd.nextInt((int) churnEveryMs * 2);
                                long until = System.currentTimeMillis() + life;
                                while (!stopChurn && System.currentTimeMillis() < until) {
                                    Thread.sleep(50);
                                }
                                // 번갈아 SIGTERM(정상 종료 경로는 없음, JVM 만 내려감) 과 SIGKILL. 둘 다 그룹을 떠난다는 말 없이 사라진다
                                if (k % 2 == 0) {
                                    extra.destroyForcibly();
                                    churnKilledHard.incrementAndGet();
                                } else {
                                    extra.destroy();
                                    churnKilledSoft.incrementAndGet();
                                }
                                extra.waitFor(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                return;
                            }
                        }
                    }, "churner-" + tag);
                    churner.start();
                }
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
                        sentAt = sent;
                        if (JMX_PORT > 0 && "share".equals(mode)) {
                            jmxPre = jmx("zb-" + tag);
                        }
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
                                if (JMX_PORT > 0 && "share".equals(mode)) {
                                    jmxPost = jmx("zb-" + tag);
                                }
                                stopChurn = true;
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
                stopChurn = true;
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

    /** 소비자 로그의 TBATCH 줄을 모아 건당 구간 시간(ms)과 소비자별 처리 건수를 낸다. */
    static String timing(String tag, int consumers) throws IOException {
        long n = 0, poll = 0, db = 0, bank = 0, hooks = 0, ack = 0, batch = 0;
        List<Long> perConsumer = new ArrayList<>();
        for (int c = 0; c < consumers; c++) {
            Path log = Path.of("build/zb-share-logs/" + tag + "-" + (char) ('A' + c) + ".log");
            long mine = 0;
            if (Files.exists(log)) {
                for (String line : Files.readAllLines(log)) {
                    if (!line.startsWith("TBATCH ")) {
                        continue;
                    }
                    Map<String, Long> kv = new HashMap<>();
                    for (String part : line.substring(7).split(" ")) {
                        String[] x = part.split("=");
                        kv.put(x[0], Long.parseLong(x[1]));
                    }
                    n += kv.get("n");
                    mine += kv.get("n");
                    poll += kv.get("poll");
                    db += kv.get("db");
                    bank += kv.get("bank");
                    hooks += kv.get("hooks");
                    ack += kv.get("ack");
                    batch += kv.get("batch");
                }
            }
            perConsumer.add(mine);
        }
        if (n == 0) {
            return "| - | - | - | - | - | - | " + perConsumer + " |";
        }
        double d = n * 1000.0;
        // other = 배치 처리 시간에서 db · bank · hooks · ack 를 뺀 나머지(로그 출력 · 직렬화 등)
        return String.format("| %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %s |", poll / d, db / d, bank / d, hooks / d, ack / d,
                (batch - db - bank - hooks - ack) / d, perConsumer);
    }

    /** 빈 시간 쪼개기: 소비자 로그의 TBATCH idle · EPOLL · 마지막 CMETRIC 을 모은다 */
    static String idleStats(String tag, int consumers) throws IOException {
        long n = 0, busyUs = 0, idleUs = 0, idleBatches = 0;
        List<Long> empties = new ArrayList<>();
        double fetchLatAvg = 0;
        int latCount = 0;
        for (int c = 0; c < consumers; c++) {
            Path log = Path.of("build/zb-share-logs/" + tag + "-" + (char) ('A' + c) + ".log");
            if (!Files.exists(log)) {
                continue;
            }
            String lastMetric = null;
            for (String line : Files.readAllLines(log)) {
                if (line.startsWith("EPOLL us=")) {
                    empties.add(Long.parseLong(line.substring(9).trim()));
                } else if (line.startsWith("CMETRIC ")) {
                    lastMetric = line;
                } else if (line.startsWith("TBATCH ")) {
                    Map<String, Long> kv = new HashMap<>();
                    for (String part : line.substring(7).split(" ")) {
                        String[] x = part.split("=");
                        kv.put(x[0], Long.parseLong(x[1]));
                    }
                    n += kv.get("n");
                    busyUs += kv.get("poll") + kv.get("batch");
                    if (kv.get("idle") >= 0) {
                        idleUs += kv.get("idle");
                        idleBatches++;
                    }
                }
            }
            if (lastMetric != null) {
                for (String part : lastMetric.split(" ")) {
                    if (part.startsWith("fetch-latency-avg=")) {
                        double v = Double.parseDouble(part.substring(18));
                        if (!Double.isNaN(v)) {
                            fetchLatAvg += v;
                            latCount++;
                        }
                    }
                }
            }
        }
        java.util.Collections.sort(empties);
        long emptySum = empties.stream().mapToLong(Long::longValue).sum();
        String p50 = empties.isEmpty() ? "-" : String.format("%.1f", empties.get(empties.size() / 2) / 1000.0);
        String p95 = empties.isEmpty() ? "-" : String.format("%.1f", empties.get(Math.min(empties.size() - 1, (int) (empties.size() * 0.95))) / 1000.0);
        // 건당 값: 일한 시간(poll + 배치), 배치 사이 빈 시간, 그중 빈 poll 이 차지한 시간, 빈 poll 수
        return String.format("| %.1f | %.1f | %.1f | %.2f | %s | %s | %s |", busyUs / (n * 1000.0), idleUs / (n * 1000.0),
                emptySum / (n * 1000.0), empties.size() / (double) n, p50, p95,
                latCount == 0 ? "-" : String.format("%.1f", fetchLatAvg / latCount));
    }

    /** 생산이 끝난 순간부터 가장 먼저 처리를 시작한 소비자까지(ms). 소비자 로그 PROC t= 기준 */
    static long startDelay(String tag, int consumers, long sentAt) throws IOException {
        long first = Long.MAX_VALUE;
        for (int c = 0; c < consumers; c++) {
            Path log = Path.of("build/zb-share-logs/" + tag + "-" + (char) ('A' + c) + ".log");
            if (!Files.exists(log)) {
                continue;
            }
            for (String line : Files.readAllLines(log)) {
                if (line.startsWith("PROC t=")) {
                    first = Math.min(first, Long.parseLong(line.substring(7, line.indexOf(' ', 7))));
                    break;
                }
            }
        }
        return first == Long.MAX_VALUE ? -1 : first - sentAt;
    }

    @Test
    @DisplayName("공유 그룹 시작 지연(#557, 결과를 본 뒤 더함): 생산 전 배정을 기다릴 때와 3초만 기다릴 때")
    void shareStart() throws Exception {
        int rounds = Integer.getInteger("zb.ss.rounds", 3);
        int n = Integer.getInteger("zb.ss.consumers", 4);
        String modes = System.getProperty("zb.ss.ackmodes", "SYNC1,IMPLICIT1,BATCH10");
        System.out.println("SS 조건: 브로커 " + KAFKA.getDockerImageName() + ", 지급 " + TP_PAYOUTS + ", 은행 API " + TP_BANK_MS
                + "ms, 소비자 " + n + ", 회차 " + rounds + ", 확인 방식 " + modes);
        System.out.println("SS | 회차 | 칸 | 생산 시작 기준 | 전부 지급까지(ms) | 건/s | 시작 지연 ms | 배정까지 ms | 첫 처리 뒤 건/s | 이중 지급 | 누락 "
                + "| poll | db | bank | hooks | ack | other | 소비자별 건수 | t0 | t1 |");
        for (int round = 1; round <= rounds; round++) {
            List<String[]> plan = new ArrayList<>();
            plan.add(new String[]{"group", "1", "-", "assigned"});
            plan.add(new String[]{"group", String.valueOf(n), "-", "assigned"});
            for (String settle : new String[]{"fixed3s", "assigned"}) {
                for (String m : modes.split(",")) {
                    plan.add(new String[]{"share", "1", m.trim(), settle});
                }
            }
            for (String[] pl : plan) {
                String mode = pl[0];
                int parts = Integer.parseInt(pl[1]);
                String label = "group".equals(mode) ? "group-P" + parts : "share-" + pl[2];
                String tag = "ss-" + label.toLowerCase() + "-" + pl[3] + "-r" + round;
                Run run = new Run(mode, "share".equals(mode) ? "S7" : "L7", null, 0, 30_000, TP_BANK_MS, parts, tag);
                if ("share".equals(mode)) {
                    run.ackMode = pl[2];
                    run.waitAssigned = "assigned".equals(pl[3]);
                }
                long t0 = System.currentTimeMillis() / 1000;
                Result r = run.execute(n, TP_PAYOUTS);
                long t1 = System.currentTimeMillis() / 1000;
                long ms = r.waveMs().get(0);
                long delay = startDelay(tag, n, run.sentAt);
                System.out.printf("SS | %d | %s | %s | %d | %.1f | %d | %d | %.1f | %d | %d %s %d | %d |%n", round, label, pl[3], ms,
                        ms > 0 ? TP_PAYOUTS * 1000.0 / ms : -1, delay, run.assignedAfterMs,
                        ms > delay && delay >= 0 ? TP_PAYOUTS * 1000.0 / (ms - delay) : -1, r.doubled(), r.missing(), timing(tag, n), t0, t1);
                assertThat(r.missing()).as(tag + " 누락").isZero();
                assertThat(r.doubled()).as(tag + " 이중 지급").isZero();
            }
        }
    }

    /** 앞뒤 두 장의 차이. 히스토그램은 구간 평균(합의 차 / 개수의 차) */
    static String brokerDelta(Map<String, double[]> a, Map<String, double[]> b, int payouts) {
        if (a == null || b == null) {
            return "| - | - | - | - | - | - | - | - |";
        }
        java.util.function.Function<String, Double> cnt = k -> b.get(k)[0] - a.get(k)[0];
        java.util.function.Function<String, String> mean = k -> {
            double c = b.get(k)[0] - a.get(k)[0];
            return c <= 0 ? "-" : String.format("%.1f", (b.get(k)[1] - a.get(k)[1]) / c);
        };
        // 구간 안 ShareFetch 수(건당), 평균 총 시간, 대기열(remote) 시간, 로컬 처리 시간, 만료, ShareAcknowledge 평균, fetch lock 평균, 획득 평균
        return String.format("| %.0f (%.2f/건) | %s | %s | %s | %.0f | %s | %s | %s |", cnt.apply("fetchReq"), cnt.apply("fetchReq") / payouts,
                mean.apply("fetchTotal"), mean.apply("fetchRemote"), mean.apply("fetchLocal"), cnt.apply("expires"),
                mean.apply("ackTotal"), mean.apply("fetchLock"), mean.apply("acquire"));
    }

    @Test
    @DisplayName("공유 그룹 빈 시간 원인: 소비자 빈 poll 과 브로커 ShareFetch 대기열 시간을 같은 구간에서 잰다, fetch.max.wait.ms 바꿔 보기")
    void shareIdle() throws Exception {
        if (JMX_PORT <= 0) {
            throw new IllegalStateException("-Dzb.jmx.port 가 필요하다");
        }
        int rounds = Integer.getInteger("zb.si.rounds", 3);
        int n = Integer.getInteger("zb.si.consumers", 4);
        String waits = System.getProperty("zb.si.waits", "500,50");
        String modes = System.getProperty("zb.si.ackmodes", "SYNC1,IMPLICIT1");
        System.out.println("SI 조건: 브로커 " + KAFKA.getDockerImageName() + ", 지급 " + TP_PAYOUTS + ", 은행 API " + TP_BANK_MS
                + "ms, 소비자 " + n + ", 회차 " + rounds + ", fetch.max.wait.ms " + waits + ", 확인 방식 " + modes);
        System.out.println("SI | 회차 | 칸 | 전부 지급까지(ms) | 건/s | 이중 지급 | 누락 | 시작 지연 ms | 건당 일한 ms | 건당 빈 ms | 그중 빈 poll ms | 빈 poll/건 "
                + "| 빈 poll p50 | 빈 poll p95 | 클라 fetch 왕복 평균 | ShareFetch 수 | 브로커 총 ms | 대기열 ms | 로컬 ms | 만료 | ack ms "
                + "| fetch lock ms | 획득 ms | 소비자별 건수 | t0 | t1 |");
        for (int round = 1; round <= rounds; round++) {
            List<String[]> plan = new ArrayList<>();
            plan.add(new String[]{"group", String.valueOf(n), "-", "-"});
            for (String w : waits.split(",")) {
                for (String m : modes.split(",")) {
                    plan.add(new String[]{"share", "1", m.trim(), w.trim()});
                }
            }
            for (String[] pl : plan) {
                String mode = pl[0];
                int parts = Integer.parseInt(pl[1]);
                String label = "group".equals(mode) ? "group-P" + parts : "share-" + pl[2] + "-w" + pl[3];
                String tag = "si-" + label.toLowerCase() + "-r" + round;
                Run run = new Run(mode, "share".equals(mode) ? "S7" : "L7", null, 0, 30_000, TP_BANK_MS, parts, tag);
                if ("share".equals(mode)) {
                    run.ackMode = pl[2];
                    run.fetchWait = pl[3];
                }
                long t0 = System.currentTimeMillis() / 1000;
                Result r = run.execute(n, TP_PAYOUTS);
                long t1 = System.currentTimeMillis() / 1000;
                long ms = r.waveMs().get(0);
                String counts = timing(tag, n);
                counts = counts.substring(counts.lastIndexOf('['), counts.lastIndexOf(']') + 1);
                System.out.printf("SI | %d | %s | %d | %.1f | %d | %d | %d %s %s %s | %d | %d |%n", round, label, ms,
                        ms > 0 ? TP_PAYOUTS * 1000.0 / ms : -1, r.doubled(), r.missing(), startDelay(tag, n, run.sentAt),
                        "share".equals(mode) ? idleStats(tag, n) : "| - | - | - | - | - | - | - |",
                        brokerDelta(run.jmxPre, run.jmxPost, TP_PAYOUTS).substring(2), counts, t0, t1);
                assertThat(r.missing()).as(tag + " 누락").isZero();
                assertThat(r.doubled()).as(tag + " 이중 지급").isZero();
            }
        }
    }

    @Test
    @DisplayName("처리량 격자: 공유 그룹 확인 방식 × 소비자 수, 소비자 그룹 파티션 1 · 파티션 = 소비자 대조")
    void throughputGrid() throws Exception {
        int rounds = Integer.getInteger("zb.tp.rounds", 3);
        String modes = System.getProperty("zb.tp.ackmodes", "SYNC1,IMPLICIT1,BATCH10");
        String counts = System.getProperty("zb.tp.consumer-list", "2,4,8");
        System.out.println("TPG 조건: 브로커 " + KAFKA.getDockerImageName() + ", 지급 " + TP_PAYOUTS + ", 은행 API " + TP_BANK_MS
                + "ms, 회차 " + rounds + ", 확인 방식 " + modes + ", 소비자 " + counts);
        System.out.println("TPG | 회차 | 방식 | 소비자 | 파티션 | 전부 지급까지(ms) | 건/s | 이중 지급 | 누락 | 처리 오류 "
                + "| poll | db | bank | hooks | ack | other | 소비자별 건수 | t0 | t1 |");
        Map<String, List<Double>> perSecs = new java.util.LinkedHashMap<>();
        for (int round = 1; round <= rounds; round++) {
            for (String cs : counts.split(",")) {
                int n = Integer.parseInt(cs.trim());
                List<String[]> plan = new ArrayList<>();
                plan.add(new String[]{"group", "1", "-"});
                plan.add(new String[]{"group", String.valueOf(n), "-"});
                for (String m : modes.split(",")) {
                    plan.add(new String[]{"share", "1", m.trim()});
                }
                for (String[] pl : plan) {
                    String mode = pl[0];
                    int parts = Integer.parseInt(pl[1]);
                    String label = "group".equals(mode) ? "group-P" + parts : "share-" + pl[2];
                    String tag = "tpg-" + label.toLowerCase() + "-c" + n + "-r" + round;
                    Run run = new Run(mode, "share".equals(mode) ? "S7" : "L7", null, 0, 30_000, TP_BANK_MS, parts, tag);
                    if ("share".equals(mode)) {
                        run.ackMode = pl[2];
                    }
                    long t0 = System.currentTimeMillis() / 1000;
                    Result r = run.execute(n, TP_PAYOUTS);
                    long t1 = System.currentTimeMillis() / 1000;
                    long ms = r.waveMs().get(0);
                    double perSec = ms > 0 ? TP_PAYOUTS * 1000.0 / ms : -1;
                    perSecs.computeIfAbsent(label + " c" + n, k -> new ArrayList<>()).add(perSec);
                    System.out.printf("TPG | %d | %s | %d | %d | %d | %.1f | %d | %d | %d %s %d | %d |%n", round, label, n, parts, ms, perSec,
                            r.doubled(), r.missing(), r.errors(), timing(tag, n), t0, t1);
                    assertThat(r.missing()).as(tag + " 누락").isZero();
                    assertThat(r.doubled()).as(tag + " 이중 지급").isZero();
                }
            }
        }
        System.out.println("TPG-SUM | 칸 | 건/s 회차별 | 중앙값 |");
        perSecs.forEach((k, v) -> {
            List<Double> sorted = new ArrayList<>(v);
            java.util.Collections.sort(sorted);
            System.out.printf("TPG-SUM | %s | %s | %.1f |%n", k, v, sorted.get(sorted.size() / 2));
        });
    }

    /** 한 실행의 모든 소비자 로그(안정 A.. + 연타 X..)에서 문자열이 든 줄 수와, 두 번 넘게 처리된 지급 수를 센다. */
    static Map<String, Long> scanLogs(String tag, List<String> names) throws IOException {
        Map<String, Long> m = new java.util.LinkedHashMap<>();
        String[] keys = {"STALE_MEMBER_EPOCH", "UNKNOWN_MEMBER_ID", "FENCED_MEMBER_EPOCH", "COMMITFAIL", "to FENCED", "Kafka version: 4.4.0"};
        for (String k : keys) {
            m.put(k, 0L);
        }
        Map<String, Integer> proc = new HashMap<>();
        for (String name : names) {
            Path log = Path.of("build/zb-share-logs/" + tag + "-" + name + ".log");
            if (!Files.exists(log)) {
                continue;
            }
            for (String line : Files.readAllLines(log)) {
                for (String k : keys) {
                    if (line.contains(k)) {
                        m.merge(k, 1L, Long::sum);
                    }
                }
                if (line.startsWith("PROC ")) {
                    proc.merge(line.split(" ")[1], 1, Integer::sum);
                }
            }
        }
        m.put("processedTwice", proc.values().stream().filter(v -> v > 1).count());
        return m;
    }

    @Test
    @DisplayName("새 프로토콜 리밸런스 연타: 소비자를 계속 띄웠다 죽일 때 지나친 펜싱 · 토큰 역전 · 누락")
    void churn() throws Exception {
        int rounds = Integer.getInteger("zb.churn.rounds", 3);
        int payouts = Integer.getInteger("zb.churn.payouts", 400);
        int partitions = Integer.getInteger("zb.churn.partitions", 8);
        int stable = Integer.getInteger("zb.churn.stable", 4);
        long every = Long.getLong("zb.churn.every-ms", 1_000);
        long bank = Long.getLong("zb.churn.bank-ms", 50);
        System.out.printf("CH 조건: 브로커 %s, 지급 %d, 파티션 %d, 안정 소비자 %d, 연타 소비자 수명 %d~%dms(번갈아 SIGTERM/SIGKILL), 은행 %dms, 세션 6초, 펜싱 L7, 새 프로토콜%n",
                KAFKA.getDockerImageName(), payouts, partitions, stable, every, every * 3, bank);
        System.out.println("CH | 회차 | 전부 지급까지(ms) | 띄움 | SIGKILL | SIGTERM | 배정 | 회수 | 이중 지급 | 누락 | 같은 토큰 인수 | 높은 토큰 인수 "
                + "| 낡음으로 건너뜀 | 조회로 막음 | 두 번 넘게 처리 | STALE_MEMBER_EPOCH 줄 | UNKNOWN_MEMBER_ID 줄 | COMMITFAIL | FENCED 전환 | 4.4.0 로그 | 처리 오류 | t0 | t1 |");
        List<Result> all = new ArrayList<>();
        for (int round = 1; round <= rounds; round++) {
            String tag = "ch-r" + round;
            Run run = new Run("group", "L7", null, 0, 30_000, bank, partitions, tag);
            run.churnEveryMs = every;
            long t0 = System.currentTimeMillis() / 1000;
            Result r = run.execute(stable, payouts);
            long t1 = System.currentTimeMillis() / 1000;
            List<String> names = new ArrayList<>();
            for (int c = 0; c < stable; c++) {
                names.add(String.valueOf((char) ('A' + c)));
            }
            names.addAll(run.churnNames);
            Map<String, Long> scan = scanLogs(tag, names);
            System.out.printf("CH | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d |%n",
                    round, r.waveMs().get(0), run.churnSpawned.get(), run.churnKilledHard.get(), run.churnKilledSoft.get(),
                    run.ev("assigned"), run.ev("revoked"), r.doubled(), r.missing(), run.ev("takeEqual"), run.ev("takeHigher"),
                    r.fencedByUs(), r.lookupsSaved(), scan.get("processedTwice"), scan.get("STALE_MEMBER_EPOCH"),
                    scan.get("UNKNOWN_MEMBER_ID"), scan.get("COMMITFAIL"), scan.get("to FENCED"), scan.get("Kafka version: 4.4.0"), r.errors(), t0, t1);
            if (round == 1) {
                System.out.println("CH 그룹 설정 확인(" + tag + "): " + run.groupConfig.replace('\n', ' '));
            }
            all.add(r);
        }
        assertThat(all).allSatisfy(r -> {
            assertThat(r.doubled()).as("이중 지급").isZero();
            assertThat(r.missing()).as("누락").isZero();
        });
    }
}
