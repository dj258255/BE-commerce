package com.beomsu.becommerce.settlement.internal;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.LogTruncationException;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 리더가 unclean 으로 바뀌면 이미 소비 · 지급한 레코드가 로그에서 사라지는지, 소비자는 어디로 돌아가는지 잰다(#549).
 *
 * <p>KRaft 컨트롤러 1대 + 브로커 2대(apache/kafka 3.9.1), 토픽 RF=2 파티션 1. 팔로워를 내려 ISR 을 리더 하나로 줄이고
 * 쓴 뒤, 리더를 내리고 뒤처진 팔로워를 unclean 으로 선출한다. 소비자는 그룹 없이 assign 으로 읽는다(오프셋 토픽이
 * 내려간 브로커에 묶이지 않게). 지급 소비자는 정책(earliest · latest · none)별로 셋, 기장 소비자는 사건 동안 위치와 에포크만
 * 남기고 내려가 있다. 구성은 unclean 켬 둘(acks 1 · all), 끔 셋(min.insync 1 · 2, 리더 죽음 여부).
 *
 * <p>실행: {@code ./gradlew -p commerce experimentTest --rerun --tests '*UncleanLeaderTruncation*'}
 */
@Tag("experiment")
class UncleanLeaderTruncationExperimentTest {

    static final DockerImageName IMAGE = DockerImageName.parse("apache/kafka:3.9.1");
    static final String CLUSTER_ID = "4L6g3nShT-eMCtK--X86sw";
    static final int WARMUP = 20;
    static final int DURING = 30;
    static final int AFTER = 10;
    static final int BASE_PORT = Integer.getInteger("uc.base-port", 29190);

    static Network network;
    static GenericContainer<?> controller;
    static final Map<Integer, GenericContainer<?>> brokers = new LinkedHashMap<>();

    record Config(String name, String acks, int minIsr, boolean unclean, boolean killLeader) {
    }

    @BeforeAll
    static void startCluster() {
        network = Network.newNetwork();
        controller = new GenericContainer<>(IMAGE)
                .withNetwork(network).withNetworkAliases("c1")
                .withEnv(Map.of(
                        "KAFKA_NODE_ID", "1",
                        "KAFKA_PROCESS_ROLES", "controller",
                        "KAFKA_LISTENERS", "CONTROLLER://:9093",
                        "KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER",
                        "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "CONTROLLER:PLAINTEXT",
                        "KAFKA_CONTROLLER_QUORUM_VOTERS", "1@c1:9093",
                        "CLUSTER_ID", CLUSTER_ID))
                .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
        controller.start();
        for (int id : List.of(2, 3)) {
            int port = BASE_PORT + id;
            Map<String, String> env = new HashMap<>();
            env.put("KAFKA_NODE_ID", Integer.toString(id));
            env.put("KAFKA_PROCESS_ROLES", "broker");
            env.put("KAFKA_LISTENERS", "INTERNAL://:9092,EXTERNAL://:" + port);
            env.put("KAFKA_ADVERTISED_LISTENERS", "INTERNAL://b" + id + ":9092,EXTERNAL://localhost:" + port);
            env.put("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT");
            env.put("KAFKA_INTER_BROKER_LISTENER_NAME", "INTERNAL");
            env.put("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER");
            env.put("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@c1:9093");
            env.put("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1");
            env.put("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1");
            env.put("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1");
            env.put("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
            env.put("CLUSTER_ID", CLUSTER_ID);
            GenericContainer<?> b = new GenericContainer<>(IMAGE)
                    .withNetwork(network).withNetworkAliases("b" + id)
                    .withEnv(env)
                    .withExposedPorts(port)
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                            new PortBinding(Ports.Binding.bindPort(port), new ExposedPort(port))))
                    .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
            b.start();
            brokers.put(id, b);
        }
    }

    @AfterAll
    static void stopCluster() {
        brokers.values().forEach(GenericContainer::stop);
        if (controller != null) {
            controller.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    static String bootstrap() {
        return "localhost:" + (BASE_PORT + 2) + ",localhost:" + (BASE_PORT + 3);
    }

    static void stopBroker(int id) {
        DockerClientFactory.instance().client().stopContainerCmd(brokers.get(id).getContainerId()).withTimeout(0).exec();
    }

    static void startBroker(int id) {
        DockerClientFactory.instance().client().startContainerCmd(brokers.get(id).getContainerId()).exec();
    }

    // ---- 한 번 실행 ----

    final class Run {
        final Config cfg;
        final String topic;
        final TopicPartition tp;
        final List<String> events = new ArrayList<>();
        final long t0 = System.currentTimeMillis();

        Run(Config cfg) {
            this.cfg = cfg;
            this.topic = "uc." + cfg.name();
            this.tp = new TopicPartition(topic, 0);
        }

        void log(String s) {
            String line = String.format("%6.1fs %s", (System.currentTimeMillis() - t0) / 1000.0, s);
            events.add(line);
            System.out.println("UC " + cfg.name() + " " + line);
        }

        AdminClient admin() {
            return AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap(),
                    AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000,
                    AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10000));
        }

        TopicPartitionInfo describe() {
            try (AdminClient a = admin()) {
                TopicDescription d = a.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
                return d.partitions().get(0);
            } catch (Exception e) {
                return null;
            }
        }

        String state() {
            TopicPartitionInfo p = describe();
            if (p == null) {
                return "조회 실패";
            }
            return "leader=" + (p.leader() == null ? "없음" : p.leader().id()) + " isr="
                    + p.isr().stream().map(Node::id).toList();
        }

        void await(String what, Predicate<TopicPartitionInfo> ok, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                TopicPartitionInfo p = describe();
                if (p != null && ok.test(p)) {
                    log(what + " 확인: " + state());
                    return;
                }
                Thread.sleep(500);
            }
            throw new IllegalStateException(what + " 이 " + timeoutMs + "ms 안에 안 됨: " + state());
        }

        KafkaProducer<String, String> producer() {
            Map<String, Object> p = new HashMap<>();
            p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap());
            p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
            p.put(ProducerConfig.ACKS_CONFIG, cfg.acks());
            p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "all".equals(cfg.acks()));
            p.put(ProducerConfig.LINGER_MS_CONFIG, 0);
            p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 2000);
            p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 6000);
            return new KafkaProducer<>(p);
        }

        /** 보내고 성공 응답을 받은 키만 돌려준다. 실패는 센다. */
        List<String> send(KafkaProducer<String, String> producer, String prefix, int n, int[] rejected) {
            List<Future<?>> fs = new ArrayList<>();
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                String k = prefix + i;
                keys.add(k);
                fs.add(producer.send(new ProducerRecord<>(topic, k, "payout")));
            }
            List<String> acked = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                try {
                    fs.get(i).get(15, TimeUnit.SECONDS);
                    acked.add(keys.get(i));
                } catch (Exception e) {
                    rejected[0]++;
                }
            }
            return acked;
        }

        KafkaConsumer<String, String> consumer(String reset) {
            KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap(),
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, reset,
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
            c.assign(List.of(tp));
            if ("none".equals(reset)) {
                c.seekToBeginning(List.of(tp)); // 처음 위치는 정해 준다. 이후 잘림 처리는 정책대로
            }
            return c;
        }

        /** 소비자 하나가 읽은 것: (오프셋, 키) 순서대로. */
        final class Reader {
            final String name;
            final String reset;
            final KafkaConsumer<String, String> c;
            final List<String> read = new ArrayList<>();
            final List<Long> offsets = new ArrayList<>();
            final List<String> truncations = new ArrayList<>();
            Optional<Integer> lastEpoch = Optional.empty();

            Reader(String name, String reset) {
                this.name = name;
                this.reset = reset;
                this.c = consumer(reset);
            }

            /** 내려가 있다가 다시 뜬 소비자: 커밋해 둔 위치(와 에포크)에서 시작한다. */
            Reader(String name, String reset, long position, Optional<Integer> epoch) {
                this.name = name;
                this.reset = reset;
                this.c = consumer(reset);
                c.seek(tp, new OffsetAndMetadata(position, epoch, ""));
            }

            /** 조건이 될 때까지 또는 시간이 다 될 때까지 읽는다. */
            void pollUntil(Predicate<Reader> done, long timeoutMs) {
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (System.currentTimeMillis() < deadline && !done.test(this)) {
                    try {
                        for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(200))) {
                            read.add(r.key());
                            offsets.add(r.offset());
                            lastEpoch = r.leaderEpoch();
                        }
                    } catch (LogTruncationException e) {
                        // 정책 none: 갈라진 지점을 실어 던진다. 그 지점으로 직접 옮긴다
                        OffsetAndMetadata div = e.divergentOffsets().get(tp);
                        truncations.add("LogTruncationException 위치 " + e.offsetOutOfRangePartitions().get(tp)
                                + " 갈라진 지점 " + (div == null ? "없음" : div.offset()));
                        c.seek(tp, div == null ? 0 : div.offset());
                    } catch (org.apache.kafka.clients.consumer.OffsetOutOfRangeException e) {
                        truncations.add("OffsetOutOfRangeException " + e.offsetOutOfRangePartitions() + "(장치가 처음으로 되돌림)");
                        c.seekToBeginning(List.of(tp));
                    }
                }
            }

            long position() {
                try {
                    return c.position(tp, Duration.ofSeconds(5));
                } catch (Exception e) {
                    return -1;
                }
            }
        }

        Result execute() throws Exception {
            try (AdminClient a = admin()) {
                NewTopic t = new NewTopic(topic, Map.of(0, List.of(2, 3)))
                        .configs(Map.of("min.insync.replicas", Integer.toString(cfg.minIsr()),
                                "unclean.leader.election.enable", Boolean.toString(cfg.unclean())));
                a.createTopics(List.of(t)).all().get(30, TimeUnit.SECONDS);
            }
            await("두 복제본 동기화", p -> p.leader() != null && p.leader().id() == 2 && p.isr().size() == 2, 30_000);

            int[] rejectedWarm = {0};
            int[] rejectedDuring = {0};
            int[] rejectedAfter = {0};
            int[] offlineRejected = {0};
            List<String> ackedWarm;
            List<String> ackedDuring;
            List<String> ackedAfter = List.of();
            Map<String, Reader> payout = new LinkedHashMap<>();
            Reader ledger;
            long ledgerPos;
            Optional<Integer> ledgerEpoch;
            List<String> ledgerReadBefore;
            long payoutPositionBefore;
            try (KafkaProducer<String, String> producer = producer()) {
                ackedWarm = send(producer, "w", WARMUP, rejectedWarm);
                for (String reset : List.of("earliest", "latest", "none")) {
                    Reader r = new Reader("지급-" + reset, reset);
                    if ("latest".equals(reset)) {
                        r.c.seekToBeginning(List.of(tp)); // 처음 위치만 맞춘다. 잘림 뒤 정책 차이를 보려는 것
                    }
                    payout.put(reset, r);
                }
                ledger = new Reader("기장", "earliest");
                for (Reader r : payout.values()) {
                    r.pollUntil(x -> x.read.size() >= WARMUP, 30_000);
                }
                ledger.pollUntil(x -> x.read.size() >= WARMUP, 30_000);
                // 처음에는 기장 소비자를 poll 만 멈춰 쉬게 했는데, 미리 보낸 fetch 가 사건 중 레코드를 받아 두어 기장이
                // 그것을 읽어 버렸다(지급됐는데 기장 없음 2 · 6). 내려가 있던 소비자처럼 닫았다가 위치 · 에포크로 다시 연다
                ledgerPos = ledger.offsets.get(ledger.offsets.size() - 1) + 1;
                ledgerEpoch = ledger.lastEpoch;
                ledgerReadBefore = new ArrayList<>(ledger.read);
                ledger.c.close();
                log("준비: 웜업 " + ackedWarm.size() + "건을 지급 소비자 셋과 기장 소비자가 모두 읽음. 기장 소비자는 위치 "
                        + ledgerPos + "(에포크 " + ledgerEpoch.orElse(-1) + ")를 남기고 내려간다");

                stopBroker(3);
                log("팔로워(3) 정지");
                await("ISR 이 리더 하나로 줄어듦", p -> p.isr().size() == 1 && p.isr().get(0).id() == 2, 60_000);

                ackedDuring = send(producer, "d", DURING, rejectedDuring);
                log("사건 중 쓰기: 성공 응답 " + ackedDuring.size() + " · 거절 " + rejectedDuring[0]);
                for (Reader r : payout.values()) {
                    r.pollUntil(x -> x.read.size() >= WARMUP + ackedDuring.size(), 20_000);
                }
                payoutPositionBefore = payout.get("earliest").position();
                log("지급 소비자가 사건 중 레코드까지 읽고 지급: 위치 " + payoutPositionBefore);

                if (cfg.unclean()) {
                    stopBroker(2);
                    log("리더(2) 정지");
                    startBroker(3);
                    log("뒤처진 팔로워(3) 시작");
                    Thread.sleep(8_000); // 브로커 3 등록을 기다린다
                    var exec = brokers.get(3).execInContainer("/opt/kafka/bin/kafka-leader-election.sh",
                            "--bootstrap-server", "b3:9092", "--election-type", "unclean", "--topic", topic, "--partition", "0");
                    log("unclean 선출 도구: exit " + exec.getExitCode() + " " + exec.getStdout().trim() + " " + exec.getStderr().trim());
                    await("새 리더(3)", p -> p.leader() != null && p.leader().id() == 3, 60_000);
                    ackedAfter = send(producer, "a", AFTER, rejectedAfter);
                    log("새 리더에 쓰기: 성공 응답 " + ackedAfter.size() + " · 거절 " + rejectedAfter[0]);
                    startBroker(2);
                    log("옛 리더(2) 시작");
                    await("옛 리더가 팔로워로 복귀", p -> p.isr().size() == 2, 90_000);
                } else if (cfg.killLeader()) {
                    // unclean 을 끈 채 리더가 죽으면: ISR 밖의 3 은 리더가 될 수 없다. 옛 리더가 돌아올 때까지 리더 없음
                    stopBroker(2);
                    log("리더(2) 정지");
                    startBroker(3);
                    log("팔로워(3) 시작");
                    Thread.sleep(15_000);
                    log("15초 뒤 상태: " + state());
                    send(producer, "x", AFTER, offlineRejected);
                    log("리더 없는 동안 쓰기: 거절 " + offlineRejected[0] + " / " + AFTER);
                    startBroker(2);
                    log("옛 리더(2) 시작");
                    await("리더 복귀와 ISR 회복", p -> p.leader() != null && p.isr().size() == 2, 90_000);
                    ackedAfter = send(producer, "a", AFTER, rejectedAfter);
                    log("회복 뒤 쓰기: 성공 응답 " + ackedAfter.size() + " · 거절 " + rejectedAfter[0]);
                } else {
                    startBroker(3);
                    log("팔로워(3) 다시 시작(리더는 그대로)");
                    await("ISR 회복", p -> p.isr().size() == 2, 90_000);
                    ackedAfter = send(producer, "a", AFTER, rejectedAfter);
                    log("회복 뒤 쓰기: 성공 응답 " + ackedAfter.size() + " · 거절 " + rejectedAfter[0]);
                }
            }

            final List<String> after = ackedAfter;
            for (Reader r : payout.values()) {
                int before = r.read.size();
                r.pollUntil(x -> x.read.stream().skip(before).filter(after::contains).count() >= after.size(), 30_000);
            }
            ledger = new Reader("기장(재시작)", "earliest", ledgerPos, ledgerEpoch);
            ledger.read.addAll(ledgerReadBefore);
            ledger.pollUntil(x -> x.read.containsAll(after), 30_000);
            // 에포크 없이 재시작한 지급 소비자: 선출 전 위치만 들고 다시 뜬다(옛 클라이언트 · 에포크 없는 커밋 · 손으로 seek)
            Map<String, Reader> restarted = new LinkedHashMap<>();
            for (String reset : List.of("earliest", "latest", "none")) {
                Reader r = new Reader("지급 재시작(에포크 없음)-" + reset, reset, payoutPositionBefore, Optional.empty());
                r.pollUntil(x -> false, 8_000);
                restarted.put(reset, r);
            }

            // 최종 로그: 처음부터 다시 읽는다
            Reader truth = new Reader("최종 로그", "earliest");
            truth.pollUntil(x -> false, 8_000);
            Set<String> finalLog = new LinkedHashSet<>(truth.read);

            List<String> lostAcked = new ArrayList<>();
            for (List<String> ks : List.of(ackedWarm, ackedDuring, ackedAfter)) {
                for (String k : ks) {
                    if (!finalLog.contains(k)) {
                        lostAcked.add(k);
                    }
                }
            }
            Set<String> paid = new LinkedHashSet<>(payout.get("earliest").read);
            Set<String> ledgered = new LinkedHashSet<>(ledger.read);
            long paidNoLedger = paid.stream().filter(k -> !ledgered.contains(k)).count();

            // 오프셋을 멱등 키로 쓰는 소비자라면: 잘림 뒤 새 레코드가 이미 처리한 오프셋 자리에 들어오면 건너뛴다
            Reader ep = payout.get("earliest");
            int cut = Math.min(WARMUP + ackedDuring.size(), ep.offsets.size());
            Set<Long> processedOffsets = new LinkedHashSet<>(ep.offsets.subList(0, cut));
            long offsetKeyCollisions = 0;
            for (int i = cut; i < ep.offsets.size(); i++) {
                if (after.contains(ep.read.get(i)) && processedOffsets.contains(ep.offsets.get(i))) {
                    offsetKeyCollisions++;
                }
            }

            Map<String, String> behaviour = new LinkedHashMap<>();
            for (var e : payout.entrySet()) {
                Reader r = e.getValue();
                int idx = WARMUP + ackedDuring.size();
                List<Long> offs = r.offsets.subList(Math.min(idx, r.offsets.size()), r.offsets.size());
                List<String> keys = r.read.subList(Math.min(idx, r.read.size()), r.read.size());
                long rereadWarm = keys.stream().filter(k -> k.startsWith("w")).count();
                long missedAfter = after.stream().filter(k -> !keys.contains(k)).count();
                behaviour.put(e.getKey(), String.format("사건 뒤 첫 오프셋 %s · 다시 읽은 웜업 %d · 놓친 새 레코드 %d%s",
                        offs.isEmpty() ? "-" : offs.get(0), rereadWarm, missedAfter,
                        r.truncations.isEmpty() ? "" : " · " + r.truncations));
            }
            for (var e : restarted.entrySet()) {
                Reader r = e.getValue();
                long rereadWarm = r.read.stream().filter(k -> k.startsWith("w")).count();
                long missedAfter = after.stream().filter(k -> !r.read.contains(k)).count();
                behaviour.put("재시작 · 에포크 없음 · " + e.getKey(), String.format("첫 오프셋 %s · 다시 읽은 웜업 %d · 놓친 새 레코드 %d%s",
                        r.offsets.isEmpty() ? "-" : r.offsets.get(0), rereadWarm, missedAfter,
                        r.truncations.isEmpty() ? "" : " · " + r.truncations));
                r.c.close();
            }
            payout.values().forEach(r -> r.c.close());
            ledger.c.close();
            truth.c.close();
            return new Result(cfg, ackedWarm.size(), ackedDuring.size(), rejectedDuring[0], ackedAfter.size(),
                    lostAcked.size(), payoutPositionBefore, finalLog.size(), paidNoLedger, offsetKeyCollisions,
                    offlineRejected[0], behaviour, events);
        }
    }

    record Result(Config cfg, int ackedWarm, int ackedDuring, int rejectedDuring, int ackedAfter, int lostAcked,
                  long payoutPositionBefore, int finalLogSize, long paidNoLedger, long offsetKeyCollisions,
                  int offlineRejected, Map<String, String> behaviour,
                  List<String> events) {
    }

    @Test
    @DisplayName("구성마다 성공 응답을 받은 쓰기의 유실과 소비자의 되돌아감을 잰다")
    void measure() throws Exception {
        List<Config> configs = List.of(
                new Config("a-acks1-isr1-unclean", "1", 1, true, true),
                new Config("a2-acksall-isr1-unclean", "all", 1, true, true),
                new Config("c-acksall-isr1-clean-leaderdown", "all", 1, false, true),
                new Config("b-acksall-isr2-clean", "all", 2, false, false),
                new Config("b2-acksall-isr2-clean-leaderdown", "all", 2, false, true));
        List<Result> results = new ArrayList<>();
        for (Config c : configs) {
            results.add(new Run(c).execute());
        }
        System.out.println("| 구성 | acks | min.insync | unclean | 사건 중 성공 응답 | 사건 중 거절 | 성공 응답 뒤 유실 | 지급 소비자 위치(선출 전) | 최종 로그 건수 | 지급됐는데 기장 없음 | 오프셋 키 충돌 | 리더 없는 동안 거절 |");
        System.out.println("|---|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|");
        for (Result r : results) {
            System.out.printf("| %s | %s | %d | %s | %d | %d | %d | %d | %d | %d | %d | %d |%n", r.cfg().name(), r.cfg().acks(),
                    r.cfg().minIsr(), r.cfg().unclean(), r.ackedDuring(), r.rejectedDuring(), r.lostAcked(),
                    r.payoutPositionBefore(), r.finalLogSize(), r.paidNoLedger(), r.offsetKeyCollisions(),
                    r.offlineRejected());
        }
        System.out.println();
        System.out.println("| 구성 | 지급 소비자 정책 | 잘림 뒤 동작 |");
        System.out.println("|---|---|---|");
        for (Result r : results) {
            r.behaviour().forEach((k, v) -> System.out.printf("| %s | %s | %s |%n", r.cfg().name(), k, v));
        }
        // 조건이 섰다는 증거: unclean 구성에서는 사건 중 쓰기가 성공 응답을 받았어야 한다(그래야 잘릴 것이 있다)
        assertThat(results.stream().filter(r -> r.cfg().unclean()).map(Result::ackedDuring).collect(Collectors.toList()))
                .allSatisfy(n -> assertThat(n).isPositive());
    }
}
