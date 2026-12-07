package com.beomsu.becommerce.settlement.internal;

import com.beomsu.becommerce.testsupport.SharedContainers;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 정산 지급 소비자가 리밸런스로 쫓겨났다 깨어나면 생기는 이중 지급을 방어 층별로 잰다(#547).
 *
 * <p>소비자 두 개가 한 그룹으로 지급 요청 토픽을 읽는다. 좀비로 정한 레코드를 처음 잡은 소비자는 정한 위치에서
 * P 초 멈춘다. {@code max.poll.interval.ms} 를 넘기면 그룹에서 빠지고, 다른 소비자가 같은 레코드를 마지막 커밋부터
 * 다시 처리한다. 멈췄던 소비자는 깨어나 하던 일을 마저 한다. 실제로 돈이 몇 번 나갔는지는 가짜 지급 API 가 쥔다.
 *
 * <p>펜싱 토큰은 소비자 그룹 세대 번호(generation id)다. 리밸런스마다 올라가므로 쫓겨난 소비자의 토큰은 늘 더 작다.
 *
 * <p>실행: {@code ./gradlew -p commerce experimentTest --tests '*PayoutZombie*'}
 */
@Tag("experiment")
@SpringBootTest
class PayoutZombieExperimentTest {

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    static final int PAYOUTS = Integer.getInteger("zb.payouts", 30);
    static final int ZOMBIES = Integer.getInteger("zb.zombies", 3);
    static final int POLL_INTERVAL_MS = Integer.getInteger("zb.poll-interval-ms", 3_000);
    static final long LEASE_MS = Long.getLong("zb.lease-ms", 2_000);
    static final String LAYERS = System.getProperty("zb.layers", "L0,L1,L2,L3,L4,L5,L7");
    static final String POSITIONS = System.getProperty("zb.positions", "BEFORE_CLAIM,BETWEEN_CHECK_AND_CALL,AFTER_CALL");
    static final long PAUSE_MS = Long.getLong("zb.pause-ms", 8_000);
    static final long TTL_MS = Long.getLong("zb.ttl-ms", 30_000);
    /** 멱등 키 격자(L4): "멈춘 자리:멈춤ms:TTLms,...". 비우면 건너뛴다 */
    static final String TTL_GRID = System.getProperty("zb.ttl-grid",
            "BETWEEN_CHECK_AND_CALL:8000:10000,BETWEEN_CHECK_AND_CALL:40000:10000,BETWEEN_CHECK_AND_CALL:40000:60000,"
                    + "AFTER_CALL:8000:3000,AFTER_CALL:40000:10000");

    /**
     * 방어 층.
     * <ul>
     *   <li>L0 없음
     *   <li>L1 지급 뒤 기장 표 유일 키
     *   <li>L2 지급 전 선점(임대) + 호출 직전 우리 쪽 세대 검사
     *   <li>L3 L2 + 지급 API 가 펜싱 토큰(세대)을 검사
     *   <li>L4 지급 API 멱등 키(지급 id, 수명 TTL)
     *   <li>L5 Kafka 트랜잭션(오프셋을 트랜잭션으로 커밋), 처리는 L0
     *   <li>L7 L3 + 남의 선점을 넘겨받을 때 지급 API 에 우리 키로 먼저 조회
     * </ul>
     */
    enum Layer { L0, L1, L2, L3, L4, L5, L7 }

    /** 좀비가 멈추는 자리. */
    enum Position { BEFORE_CLAIM, BETWEEN_CHECK_AND_CALL, AFTER_CALL }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "PayoutZombie");
    }

    @BeforeAll
    static void startKafka() {
        KAFKA.start();
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;

    // ---- 가짜 지급 API: 진실을 쥔다 ----

    enum PayResult { PAID, DUPLICATE_IGNORED, FENCED }

    static final class FakePayoutApi {
        private final long ttlMs;
        private final Map<String, Integer> paid = new HashMap<>();
        private final Map<String, Long> idemSeen = new HashMap<>();
        private final Map<String, Long> maxToken = new HashMap<>();
        private final Map<String, List<Long>> attempts = new HashMap<>();

        FakePayoutApi(long ttlMs) {
            this.ttlMs = ttlMs;
        }

        synchronized PayResult pay(String payoutId, String idemKey, Long token) {
            long now = System.currentTimeMillis();
            attempts.computeIfAbsent(payoutId, k -> new ArrayList<>()).add(now);
            if (token != null) {
                Long max = maxToken.get(payoutId);
                if (max != null && token < max) {
                    return PayResult.FENCED; // 더 큰 토큰을 이미 봤다. 오래된 쓰기를 거절한다
                }
                maxToken.put(payoutId, token);
            }
            if (idemKey != null) {
                Long seen = idemSeen.get(idemKey);
                if (seen != null && now - seen < ttlMs) {
                    return PayResult.DUPLICATE_IGNORED; // 키를 기억하는 동안은 같은 요청으로 본다
                }
                idemSeen.put(idemKey, now); // 처음이거나 잊었다: 새 요청으로 처리한다
            }
            paid.merge(payoutId, 1, Integer::sum);
            return PayResult.PAID;
        }

        /** 우리 키(지급 id)로 지급 여부를 조회한다. 기한 없이 남는 기록이라 TTL 과 무관하다. */
        synchronized boolean lookup(String payoutId) {
            return paid.getOrDefault(payoutId, 0) > 0;
        }

        synchronized int paidCount(String payoutId) {
            return paid.getOrDefault(payoutId, 0);
        }

        synchronized List<Long> attemptsOf(String payoutId) {
            return List.copyOf(attempts.getOrDefault(payoutId, List.of()));
        }
    }

    // ---- 한 번 실행 ----

    final class Run {
        final Layer layer;
        final Position position;
        final long pauseMs;
        final String tag;
        final String topic;
        final FakePayoutApi api;
        final Set<String> zombieIds = ConcurrentHashMap.newKeySet();
        final Set<String> zombieStarted = ConcurrentHashMap.newKeySet();
        final Set<String> zombieWoke = ConcurrentHashMap.newKeySet();
        final AtomicInteger revocations = new AtomicInteger();
        final Map<String, Integer> assigned = new ConcurrentHashMap<>();
        final AtomicInteger commitFailures = new AtomicInteger();
        final AtomicInteger ledgerDuplicates = new AtomicInteger();
        final AtomicInteger fencedByUs = new AtomicInteger();
        final AtomicInteger lookupsSaved = new AtomicInteger();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
        final TransactionTemplate tx = new TransactionTemplate(txManager);
        volatile boolean stop;

        Run(Layer layer, Position position, long pauseMs, long ttlMs, int runNo) {
            this.layer = layer;
            this.position = position;
            this.pauseMs = pauseMs;
            this.tag = layer + "-" + position.name().toLowerCase().replace('_', '-') + "-" + pauseMs + "-" + ttlMs + "-" + runNo;
            this.topic = "zb.payout." + tag;
            this.api = new FakePayoutApi(ttlMs);
        }

        String id(int i) {
            return tag + "-p" + i;
        }

        void touch() {
            lastActivity.set(System.currentTimeMillis());
        }

        /** 좀비 레코드를 처음 잡은 소비자만 멈춘다. 다시 처리하는 쪽은 멈추지 않는다. */
        void maybePause(String payoutId, Position here) {
            if (here != position || !zombieIds.contains(payoutId) || !zombieStarted.add(payoutId)) {
                return;
            }
            try {
                Thread.sleep(pauseMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            zombieWoke.add(payoutId);
            touch();
        }

        // ---- 처리 ----

        void process(String payoutId, int generation, String me) {
            switch (layer) {
                case L0, L5 -> {
                    maybePause(payoutId, Position.BEFORE_CLAIM);
                    maybePause(payoutId, Position.BETWEEN_CHECK_AND_CALL);
                    api.pay(payoutId, null, null);
                    maybePause(payoutId, Position.AFTER_CALL);
                }
                case L1 -> {
                    maybePause(payoutId, Position.BEFORE_CLAIM);
                    maybePause(payoutId, Position.BETWEEN_CHECK_AND_CALL);
                    api.pay(payoutId, null, null);
                    maybePause(payoutId, Position.AFTER_CALL);
                    try {
                        jdbc.update("insert into zb_ledger(payout_id) values (?)", payoutId);
                    } catch (DuplicateKeyException dup) {
                        ledgerDuplicates.incrementAndGet(); // 두 번째 기장은 막았지만 돈은 이미 나갔다
                    }
                }
                case L4 -> {
                    maybePause(payoutId, Position.BEFORE_CLAIM);
                    maybePause(payoutId, Position.BETWEEN_CHECK_AND_CALL);
                    api.pay(payoutId, payoutId, null);
                    maybePause(payoutId, Position.AFTER_CALL);
                }
                case L2, L3, L7 -> claimed(payoutId, generation, me);
            }
        }

        /** 선점 → 검사 → 호출 → 완료. 선점이 남의 것이면 임대가 끝날 때까지 기다렸다 넘겨받는다. */
        void claimed(String payoutId, int generation, String me) {
            maybePause(payoutId, Position.BEFORE_CLAIM);
            Claim c;
            while (true) {
                c = claim(payoutId, generation, me);
                if (c.kind != ClaimKind.WAIT) {
                    break;
                }
                sleep(Math.max(50, c.waitMs));
            }
            if (c.kind == ClaimKind.DONE || c.kind == ClaimKind.STALE) {
                if (c.kind == ClaimKind.STALE) {
                    fencedByUs.incrementAndGet();
                }
                return;
            }
            if (layer == Layer.L7 && c.kind == ClaimKind.TOOK_OVER && api.lookup(payoutId)) {
                lookupsSaved.incrementAndGet(); // 앞 주인이 이미 지급했다. 다시 부르지 않고 닫는다
                markDone(payoutId, generation);
                return;
            }
            // 호출 직전 검사: 내 세대가 아직 선점의 주인인가
            Integer epoch = jdbc.queryForObject("select epoch from zb_claim where payout_id = ?", Integer.class, payoutId);
            if (epoch == null || epoch != generation) {
                fencedByUs.incrementAndGet();
                return;
            }
            maybePause(payoutId, Position.BETWEEN_CHECK_AND_CALL);
            Long token = layer == Layer.L2 ? null : (long) generation;
            api.pay(payoutId, null, token);
            maybePause(payoutId, Position.AFTER_CALL);
            markDone(payoutId, generation);
        }

        enum ClaimKind { FRESH, TOOK_OVER, MINE, DONE, STALE, WAIT }

        record Claim(ClaimKind kind, long waitMs) {
        }

        /**
         * 없는 행에 {@code select ... for update} 를 걸면 갭 락이 잡혀 두 소비자의 INSERT 가 서로 막힌다(첫 점검에서
         * 데드락으로 소비자 스레드가 죽었다). 먼저 {@code insert ignore} 로 넣어 보고, 이미 있으면 그 행을 잠근다.
         */
        Claim claim(String payoutId, int generation, String me) {
            for (int attempt = 0; ; attempt++) {
                try {
                    return claimOnce(payoutId, generation, me);
                } catch (org.springframework.dao.PessimisticLockingFailureException lock) {
                    if (attempt >= 20) {
                        throw lock;
                    }
                    sleep(20);
                }
            }
        }

        Claim claimOnce(String payoutId, int generation, String me) {
            return tx.execute(s -> {
                long now = System.currentTimeMillis();
                int inserted = jdbc.update("insert ignore into zb_claim(payout_id, epoch, owner, lease_until, status) "
                        + "values (?,?,?,?, 'CLAIMED')", payoutId, generation, me, now + LEASE_MS);
                if (inserted == 1) {
                    return new Claim(ClaimKind.FRESH, 0);
                }
                Map<String, Object> r = jdbc.queryForMap(
                        "select epoch, owner, lease_until, status from zb_claim where payout_id = ? for update", payoutId);
                if ("DONE".equals(r.get("status"))) {
                    return new Claim(ClaimKind.DONE, 0);
                }
                int epoch = ((Number) r.get("epoch")).intValue();
                long leaseUntil = ((Number) r.get("lease_until")).longValue();
                if (epoch > generation) {
                    return new Claim(ClaimKind.STALE, 0); // 더 새 세대가 이미 가져갔다
                }
                if (me.equals(r.get("owner")) && epoch == generation) {
                    jdbc.update("update zb_claim set lease_until = ? where payout_id = ?", now + LEASE_MS, payoutId);
                    return new Claim(ClaimKind.MINE, 0);
                }
                if (leaseUntil > now) {
                    return new Claim(ClaimKind.WAIT, leaseUntil - now);
                }
                jdbc.update("update zb_claim set epoch = ?, owner = ?, lease_until = ? where payout_id = ?",
                        generation, me, now + LEASE_MS, payoutId);
                return new Claim(ClaimKind.TOOK_OVER, 0);
            });
        }

        void markDone(String payoutId, int generation) {
            jdbc.update("update zb_claim set status = 'DONE' where payout_id = ? and epoch = ?", payoutId, generation);
        }

        // ---- 소비자 ----

        void consume(String me) {
            Map<String, Object> props = new HashMap<>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ConsumerConfig.GROUP_ID_CONFIG, "zb-" + tag,
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1,
                    ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, POLL_INTERVAL_MS,
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
            KafkaProducer<String, String> txProducer = null;
            if (layer == Layer.L5) {
                txProducer = new KafkaProducer<>(Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                        ProducerConfig.TRANSACTIONAL_ID_CONFIG, "zb-" + tag + "-" + me,
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
                txProducer.initTransactions();
            }
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
                consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
                    @Override
                    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                        if (!partitions.isEmpty()) {
                            revocations.incrementAndGet();
                        }
                    }

                    @Override
                    public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                        assigned.merge(me, partitions.size(), Integer::sum);
                    }

                    @Override
                    public void onPartitionsLost(Collection<TopicPartition> partitions) {
                        if (!partitions.isEmpty()) {
                            revocations.incrementAndGet(); // poll 시간 초과로 쫓겨나면 회수가 아니라 상실로 온다
                        }
                    }
                });
                while (!stop) {
                    ConsumerRecords<String, String> records;
                    try {
                        records = consumer.poll(Duration.ofMillis(200));
                    } catch (WakeupException | RebalanceInProgressException e) {
                        continue;
                    }
                    for (ConsumerRecord<String, String> rec : records) {
                        touch();
                        int generation = consumer.groupMetadata().generationId();
                        TopicPartition tp = new TopicPartition(rec.topic(), rec.partition());
                        Map<TopicPartition, OffsetAndMetadata> offsets = Map.of(tp, new OffsetAndMetadata(rec.offset() + 1));
                        if (txProducer != null) {
                            try {
                                txProducer.beginTransaction();
                                process(rec.key(), generation, me);
                                txProducer.send(new ProducerRecord<>(topic + ".audit", rec.key(), "paid"));
                                txProducer.sendOffsetsToTransaction(offsets, consumer.groupMetadata());
                                txProducer.commitTransaction();
                            } catch (KafkaException e) {
                                commitFailures.incrementAndGet(); // 좀비의 트랜잭션은 그룹 세대가 낡아 커밋되지 않는다
                                try {
                                    txProducer.abortTransaction();
                                } catch (KafkaException ignored) {
                                    // 펜싱된 프로듀서는 abort 도 못 할 수 있다
                                }
                            }
                        } else {
                            try {
                                process(rec.key(), generation, me);
                            } catch (RuntimeException e) {
                                errors.add(me + " process " + e); // 실험 장치 오류는 결과 행에 드러낸다
                                consumer.seek(tp, rec.offset()); // 커밋하지 않고 같은 레코드를 다시 읽는다
                                continue;
                            }
                            try {
                                consumer.commitSync(offsets);
                            } catch (CommitFailedException | RebalanceInProgressException e) {
                                commitFailures.incrementAndGet(); // 쫓겨난 소비자의 커밋. 돈은 이미 나갔다
                            }
                        }
                        touch();
                    }
                }
            } catch (Exception e) {
                errors.add(me + " " + e);
            } finally {
                if (txProducer != null) {
                    txProducer.close(Duration.ofSeconds(2));
                }
            }
        }

        Result execute() throws Exception {
            try (AdminClient admin = AdminClient.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                admin.createTopics(List.of(new NewTopic(topic, 2, (short) 1), new NewTopic(topic + ".audit", 1, (short) 1)))
                        .all().get(30, TimeUnit.SECONDS);
            }
            // 처음 돌렸을 때 두 소비자가 각자 다른 좀비에서 동시에 멈춰 넘겨받을 쪽이 없는 칸이 섞였다(간격 2ms · 19ms,
            // 호출 뒤 멈춤인데 간격이 멈춤 시간과 같음). 그래서 좀비마다 물결을 나눠 보낸다. 앞 좀비가 깨어나고 처리가
            // 가라앉은 뒤에 다음 물결을 보내, 멈춤은 한 번에 하나이고 넘겨받을 소비자는 늘 살아 있게 한다.
            int perWave = PAYOUTS / ZOMBIES;
            for (int z = 0; z < ZOMBIES; z++) {
                zombieIds.add(id(z * perWave + 1));
            }
            Thread a = new Thread(() -> consume("A"), "zb-A");
            Thread b = new Thread(() -> consume("B"), "zb-B");
            a.start();
            b.start();
            long joinDeadline = System.currentTimeMillis() + 30_000;
            while (!(assigned.getOrDefault("A", 0) > 0 && assigned.getOrDefault("B", 0) > 0)) {
                if (System.currentTimeMillis() > joinDeadline) {
                    throw new IllegalStateException("두 소비자가 30초 안에 파티션을 받지 못함: " + assigned);
                }
                Thread.sleep(100);
            }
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
                    String zid = id(from + 1);
                    long waveDeadline = System.currentTimeMillis() + pauseMs + 60_000;
                    while (System.currentTimeMillis() < waveDeadline) {
                        boolean paid = true;
                        for (int i = from; i < to; i++) {
                            if (api.paidCount(id(i)) == 0) {
                                paid = false;
                                break;
                            }
                        }
                        if (zombieWoke.contains(zid) && paid && System.currentTimeMillis() - lastActivity.get() > 4_000) {
                            break;
                        }
                        Thread.sleep(200);
                    }
                }
            }
            stop = true;
            a.join(10_000);
            b.join(10_000);

            int doubled = 0;
            int missing = 0;
            int doubledZombie = 0;
            List<Long> gaps = new ArrayList<>();
            for (int i = 0; i < PAYOUTS; i++) {
                int n = api.paidCount(id(i));
                if (n == 0) {
                    missing++;
                }
                if (n > 1) {
                    doubled++;
                    if (zombieIds.contains(id(i))) {
                        doubledZombie++;
                    }
                }
            }
            for (String z : zombieIds) {
                List<Long> at = api.attemptsOf(z);
                if (at.size() >= 2) {
                    gaps.add(at.get(1) - at.get(0));
                }
            }
            return new Result(layer, position, pauseMs, api.ttlMs, zombieStarted.size(), zombieWoke.size(),
                    revocations.get(), commitFailures.get(), doubled, doubledZombie, missing,
                    ledgerDuplicates.get(), fencedByUs.get(), lookupsSaved.get(), gaps, errors.stream().limit(2).toList());
        }

        void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    record Result(Layer layer, Position position, long pauseMs, long ttlMs, int zombiesStarted, int zombiesWoke,
                  int revocations, int commitFailures, int doubled, int doubledZombie, int missing,
                  int ledgerDuplicates, int fencedByUs, int lookupsSaved, List<Long> gapsMs, List<String> errors) {
        String row() {
            return String.format("| %s | %s | %d | %d | %d/%d | %d | %d | %d | %d | %d | %d | %d | %s |%s",
                    layer, position, pauseMs, ttlMs, zombiesWoke, zombiesStarted, revocations, commitFailures,
                    doubled, missing, ledgerDuplicates, fencedByUs, lookupsSaved, gapsMs,
                    errors.isEmpty() ? "" : " " + errors);
        }
    }

    @Test
    @DisplayName("방어 층 × 좀비가 멈춘 자리마다 이중 지급과 누락을 센다")
    void measure() throws Exception {
        jdbc.execute("create table if not exists zb_ledger (payout_id varchar(128) primary key)");
        jdbc.execute("create table if not exists zb_claim (payout_id varchar(128) primary key, epoch int not null, "
                + "owner varchar(8) not null, lease_until bigint not null, status varchar(16) not null)");
        List<Result> results = new ArrayList<>();
        int runNo = 0;
        for (String l : LAYERS.split(",")) {
            for (String p : POSITIONS.split(",")) {
                Result r = new Run(Layer.valueOf(l.trim()), Position.valueOf(p.trim()), PAUSE_MS, TTL_MS, runNo++).execute();
                System.out.println("ZB " + r.row());
                results.add(r);
            }
        }
        if (!TTL_GRID.isBlank()) {
            for (String cell : TTL_GRID.split(",")) {
                String[] pt = cell.trim().split(":");
                Result r = new Run(Layer.L4, Position.valueOf(pt[0]), Long.parseLong(pt[1]), Long.parseLong(pt[2]),
                        runNo++).execute();
                System.out.println("ZB " + r.row());
                results.add(r);
            }
        }
        System.out.printf("ZB 조건: 지급 %d, 좀비 %d, max.poll.interval %dms, 임대 %dms, 파티션 2, 소비자 2%n",
                PAYOUTS, ZOMBIES, POLL_INTERVAL_MS, LEASE_MS);
        System.out.println("| 층 | 멈춘 자리 | 멈춤(ms) | 멱등 키 TTL(ms) | 깨어난 좀비 | 파티션 회수 · 상실 | 커밋 실패 | 이중 지급 | 누락 | 기장 중복 탐지 | 우리 쪽 펜싱 | 조회로 막음 | 두 호출 간격(ms) |");
        System.out.println("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|");
        results.forEach(r -> System.out.println(r.row()));
        // 조건이 섰다는 증거: 좀비가 모두 멈췄다 깨어났고, 리밸런스가 실제로 일어났어야 한다
        assertThat(results).allSatisfy(r -> {
            assertThat(r.zombiesWoke()).as(r.layer() + "/" + r.position() + " 깨어난 좀비").isEqualTo(ZOMBIES);
            assertThat(r.revocations()).as(r.layer() + "/" + r.position() + " 리밸런스").isPositive();
        });
    }
}
