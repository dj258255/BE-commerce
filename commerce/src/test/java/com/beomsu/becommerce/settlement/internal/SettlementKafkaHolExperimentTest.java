package com.beomsu.becommerce.settlement.internal;

import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.payment.PaymentConfirmedEvent;
import com.beomsu.becommerce.testsupport.SharedContainers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.KafkaException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.backoff.FixedBackOff;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 정산을 Kafka 로 소비할 때 "항목 없음 = 미도착" 보류를 어디에 둘지 잰다(#545).
 *
 * <p>인프로세스 Outbox 에서는 보류(예외)가 발행 하나만 미완료로 남긴다. Kafka 에서는 다시 배달하는 단위가 파티션
 * 오프셋이라, 같은 예외가 정책에 따라 파티션을 막거나(head-of-line) 취소를 DLT 로 빼 정산에서 지운다. 실제
 * {@link SettlementService} 를 그대로 부르고, 바꾸는 것은 Kafka 쪽 정책뿐이다.
 *
 * <ul>
 *   <li>BLOCK: 같은 오프셋에서 무한 재시도
 *   <li>RETRY_DLT: 500ms × 2 재시도 뒤 DLT(consumer-app 의 지금 설정)
 *   <li>RETRY_TOPIC: 재시도 토픽 1s → 5s → 30s 뒤 DLT. 원 파티션은 막지 않는다
 *   <li>PARK_NAIVE: 항목이 없으면 보류 표에 넣고 커밋, 승인 등록 때 그 결제의 보류분을 적용
 *   <li>PARK: 위와 같고, 보류 표에 넣은 뒤 항목을 다시 본다(넣는 사이 승인이 등록됐으면 직접 비움)
 *   <li>OUT_OF_ORDER: 순서 밖 커밋(Uber uForwarder 방식, #551). 항목이 없으면 메모리에서 500ms 마다 다시 하고 뒤 레코드는
 *       계속 처리한다. 커밋은 끝나지 않은 가장 작은 오프셋 앞까지만 한다. 스프링 컨테이너의 asyncAcks 는 앞 배치의
 *       확인이 다 올 때까지 소비를 멈춰 이 방식이 되지 않아 원시 KafkaConsumer 로 짠다
 * </ul>
 *
 * <p>부하: 주문 N 건을 초당 R 건 승인, 그중 절반가량에 부분 · 전액 취소. 주문 일부의 승인 이벤트를 D 초 늦게
 * 발행한다(아웃박스 지연 흉내). 보류 표의 경합은 자연 발생 확률이 낮아, 경합 주문 몇 건은 취소 소비자가
 * "항목 없음"을 본 뒤 승인 등록 · 비우기가 끝날 때까지 기다렸다가 보류에 넣도록 틈을 일부러 벌린다.
 *
 * <p>실행: {@code ./gradlew -p commerce experimentTest --tests '*SettlementKafkaHol*' -Dhol.delays=5,60}
 */
@Tag("experiment")
@SpringBootTest
class SettlementKafkaHolExperimentTest {

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));

    static final int ORDERS = Integer.getInteger("hol.orders", 2000);
    static final int RATE = Integer.getInteger("hol.rate", 100);
    static final int PARTITIONS = Integer.getInteger("hol.partitions", 4);
    static final double DELAYED_PCT = Double.parseDouble(System.getProperty("hol.delayed-pct", "2"));
    static final int RACE_ORDERS = Integer.getInteger("hol.race-orders", 20);
    static final String DELAYS = System.getProperty("hol.delays", "5,60");
    static final String POLICIES = System.getProperty("hol.policies", "BLOCK,RETRY_DLT,RETRY_TOPIC,PARK_NAIVE,PARK,OUT_OF_ORDER");
    static final long[] RETRY_STAGES_MS = {1_000, 5_000, 30_000};
    static final String NOT_READY = "SETTLEMENT_ITEM_NOT_READY";

    enum Policy { BLOCK, RETRY_DLT, RETRY_TOPIC, PARK_NAIVE, PARK, OUT_OF_ORDER }

    static final long OOO_RETRY_MS = 500;
    /** 순서 밖 커밋 실행에서 마지막 송신 직후 소비자를 커밋 없이 끊고, 새 소비자가 다시 읽는 시간과 건수를 잰다(#553). */
    static final boolean OOO_CRASH = Boolean.getBoolean("hol.ooo.crash");
    /**
     * 끊는 순간: 송신 도중 커밋 뒤처짐 합이 이 값을 넘을 때. "지연초:문턱" 목록이고 #551 에서 잰 최대 뒤처짐(5초 271, 60초 1,135)을
     * 보고 정했다. 처음에는 마지막 송신 직후에 끊었는데 시간표에 늦은 승인까지 들어 있어 그때는 보류가 다 풀려 뒤처짐이 0이었다.
     */
    static final String OOO_CRASH_LAG = System.getProperty("hol.ooo.crash-lag", "5:250,60:1000");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "SettlementKafkaHol");
    }

    @BeforeAll
    static void startKafka() {
        KAFKA.start();
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @Autowired SettlementService settlementService;
    @Autowired JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    // ---- 세계 ----

    record Cancel(int seq, long cancelAmount, long balance, boolean full) {
    }

    record Order(int i, String orderNo, long paymentId, long amount, List<Cancel> cancels,
                 boolean delayed, boolean race) {
        long expectedAmount() {
            return cancels.isEmpty() ? amount : cancels.get(cancels.size() - 1).balance();
        }

        boolean expectedCanceled() {
            return !cancels.isEmpty() && cancels.get(cancels.size() - 1).full();
        }

        boolean normal() {
            return !delayed && !race;
        }
    }

    record Send(long dueMs, boolean confirmed, Order order, Cancel cancel) {
    }

    static List<Order> world(String prefix, long paymentBase) {
        Random rnd = new Random(42);
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < ORDERS; i++) {
            long amount = 10_000 + (i % 9) * 1_000L;
            int r = rnd.nextInt(100);
            List<Cancel> cancels = new ArrayList<>();
            if (r < 30) {
                long c1 = amount * 3 / 10;
                cancels.add(new Cancel(1, c1, amount - c1, false));
            } else if (r < 40) {
                long c1 = amount * 3 / 10;
                long c2 = amount * 2 / 10;
                cancels.add(new Cancel(1, c1, amount - c1, false));
                cancels.add(new Cancel(2, c2, amount - c1 - c2, false));
            } else if (r < 50) {
                cancels.add(new Cancel(1, amount, 0, true));
            }
            orders.add(new Order(i, prefix + i, paymentBase + i, amount, cancels, false, false));
        }
        List<Integer> withCancel = new ArrayList<>();
        for (Order o : orders) {
            if (!o.cancels().isEmpty()) {
                withCancel.add(o.i());
            }
        }
        Collections.shuffle(withCancel, rnd);
        int delayed = (int) Math.round(ORDERS * DELAYED_PCT / 100.0);
        Set<Integer> delayedSet = new HashSet<>(withCancel.subList(0, delayed));
        Set<Integer> raceSet = new HashSet<>(withCancel.subList(delayed, delayed + RACE_ORDERS));
        List<Order> out = new ArrayList<>();
        for (Order o : orders) {
            out.add(new Order(o.i(), o.orderNo(), o.paymentId(), o.amount(), o.cancels(),
                    delayedSet.contains(o.i()), raceSet.contains(o.i())));
        }
        return out;
    }

    static List<Send> timeline(List<Order> orders, long delayMs) {
        List<Send> sends = new ArrayList<>();
        for (Order o : orders) {
            long base = o.i() * 1000L / RATE;
            long confirmedAt = o.delayed() ? base + delayMs : o.race() ? base + 300 : base;
            sends.add(new Send(confirmedAt, true, o, null));
            for (Cancel c : o.cancels()) {
                sends.add(new Send(base + 200L * c.seq(), false, o, c));
            }
        }
        sends.sort(Comparator.comparingLong(Send::dueMs));
        return sends;
    }

    // ---- 한 번 실행 ----

    final class Run {
        final Policy policy;
        final long delayMs;
        final String tag;
        final String prefix;
        final List<Order> orders;
        final Map<Long, Order> byPayment = new HashMap<>();
        final KafkaTemplate<String, String> template;
        final List<ConcurrentMessageListenerContainer<String, String>> containers = new ArrayList<>();

        final Map<String, Long> producedAt = new ConcurrentHashMap<>();
        final Map<String, Long> appliedAt = new ConcurrentHashMap<>();
        final Set<String> dlt = ConcurrentHashMap.newKeySet();
        final Set<String> holds = ConcurrentHashMap.newKeySet(); // 보류된 서로 다른 취소(재시도 횟수가 아니다)
        final AtomicLong unexpected = new AtomicLong();
        final AtomicLong maxNormalConsumeDelay = new AtomicLong();
        final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
        final Map<Long, CountDownLatch> drained = new ConcurrentHashMap<>();
        volatile long lastProgress = System.currentTimeMillis();
        volatile boolean oooStop;
        final java.util.concurrent.atomic.AtomicInteger oooAssigned = new java.util.concurrent.atomic.AtomicInteger();
        final AtomicLong maxCommitLag = new AtomicLong(-1); // 이 순간 죽으면 다시 배달될 레코드 수(전 파티션 합)
        final AtomicLong maxPending = new AtomicLong(-1);
        final Map<Integer, Long> oooLag = new ConcurrentHashMap<>();
        final Map<Integer, Integer> oooPending = new ConcurrentHashMap<>();
        final List<Thread> oooThreads = new ArrayList<>();
        volatile boolean oooReplaying;
        final AtomicLong oooConsumedSinceRestart = new AtomicLong();
        final AtomicLong replayAlreadyApplied = new AtomicLong();
        long crashLag = -1;
        long replayRecords = -1;
        long replayJoinMs = -1;
        long replayMs = -1;
        long crashAtMs = -1;
        // #559: 재배정 뒤 읽기를 worker 마다 나눈다. 다시 읽는 동안만 더한다(ns, 첫 · 마지막 레코드는 replayT0 기준 ms)
        volatile long replayT0;
        final java.util.concurrent.atomic.AtomicLongArray splitApplyNs = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitCommitNs = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitPollNs = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitFirstMs = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitLastMs = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitRecords = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        final java.util.concurrent.atomic.AtomicLongArray splitCommits = new java.util.concurrent.atomic.AtomicLongArray(PARTITIONS);
        long dbRttP50Us = -1;
        long dbRttP90Us = -1;
        boolean crashed;

        long crashThreshold() {
            for (String kv : OOO_CRASH_LAG.split(",")) {
                String[] a = kv.trim().split(":");
                if (Long.parseLong(a[0]) * 1000 == delayMs) {
                    return Long.parseLong(a[1]);
                }
            }
            throw new IllegalStateException("hol.ooo.crash-lag 에 지연 " + delayMs / 1000 + "초 문턱이 없음");
        }

        Run(Policy policy, long delayMs, int runNo) {
            this.policy = policy;
            this.delayMs = delayMs;
            this.tag = policy.name().toLowerCase().replace('_', '-') + "-" + (delayMs / 1000) + "s";
            this.prefix = "hol-" + tag + "-";
            this.orders = world(prefix, 900_000_000L + runNo * 100_000L);
            orders.forEach(o -> byPayment.put(o.paymentId(), o));
            orders.stream().filter(Order::race).forEach(o -> drained.put(o.paymentId(), new CountDownLatch(1)));
            this.template = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.ACKS_CONFIG, "all",
                    ProducerConfig.LINGER_MS_CONFIG, 0)));
        }

        String topic(String kind) {
            return "hol." + kind + "." + tag;
        }

        String key(long paymentId, int seq) {
            return paymentId + ":" + seq;
        }

        void createTopics() throws Exception {
            try (AdminClient admin = AdminClient.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                List<NewTopic> topics = new ArrayList<>();
                for (String kind : List.of("confirmed", "canceled", "dlt", "retry-0", "retry-1", "retry-2")) {
                    topics.add(new NewTopic(topic(kind), PARTITIONS, (short) 1));
                }
                admin.createTopics(topics).all().get(30, TimeUnit.SECONDS);
            }
        }

        ConcurrentMessageListenerContainer<String, String> container(String kind,
                                                                     MessageListener<String, String> listener,
                                                                     DefaultErrorHandler handler) {
            var cf = new DefaultKafkaConsumerFactory<String, String>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ConsumerConfig.GROUP_ID_CONFIG, "hol-" + tag + "-" + kind,
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 50,
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
            var props = new ContainerProperties(topic(kind));
            props.setAckMode(ContainerProperties.AckMode.RECORD);
            props.setMessageListener(listener);
            var c = new ConcurrentMessageListenerContainer<>(cf, props);
            c.setConcurrency(PARTITIONS);
            c.setCommonErrorHandler(handler);
            containers.add(c);
            return c;
        }

        /** 예상 밖 실패는 몇 번 재시도하고, 끝내 안 되면 세어 둔다(조용히 건너뛰지 않게). */
        DefaultErrorHandler countingHandler() {
            var h = new DefaultErrorHandler((rec, ex) -> {
                unexpected.incrementAndGet();
                errors.add(rec.topic() + "@" + rec.offset() + " " + rootMessage(ex));
            }, new FixedBackOff(200L, 10L));
            h.setLogLevel(KafkaException.Level.DEBUG);
            return h;
        }

        // ---- 정산 호출 ----

        PaymentCanceledEvent cancelEvent(String value) {
            try {
                return json.readValue(value, PaymentCanceledEvent.class);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** 낙관적 락 충돌(같은 항목을 승인 등록 · 보류 비우기가 동시에 건드림)은 다시 한다. 항목 없음은 그대로 던진다. */
        void applyCancel(PaymentCanceledEvent e) {
            for (int attempt = 0; ; attempt++) {
                try {
                    settlementService.reflectCancellation(e);
                    appliedAt.putIfAbsent(key(e.paymentId(), e.cancelSeq()), System.currentTimeMillis());
                    lastProgress = System.currentTimeMillis();
                    return;
                } catch (ObjectOptimisticLockingFailureException conflict) {
                    if (attempt >= 10) {
                        throw conflict;
                    }
                }
            }
        }

        boolean notReady(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (c instanceof SettlementException se && NOT_READY.equals(se.code())) {
                    return true;
                }
            }
            return false;
        }

        void onConfirmed(ConsumerRecord<String, String> rec) {
            PaymentConfirmedEvent e;
            try {
                e = json.readValue(rec.value(), PaymentConfirmedEvent.class);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
            settlementService.registerConfirmedPayment(e);
            lastProgress = System.currentTimeMillis();
            if (policy == Policy.PARK || policy == Policy.PARK_NAIVE) {
                drain(e.paymentId());
            }
            CountDownLatch latch = drained.get(e.paymentId());
            if (latch != null) {
                latch.countDown();
            }
        }

        void onCanceled(ConsumerRecord<String, String> rec) {
            PaymentCanceledEvent e = cancelEvent(rec.value());
            Order o = byPayment.get(e.paymentId());
            if (o.normal()) {
                maxNormalConsumeDelay.accumulateAndGet(System.currentTimeMillis() - rec.timestamp(), Math::max);
            }
            switch (policy) {
                case BLOCK, RETRY_DLT -> {
                    try {
                        applyCancel(e);
                    } catch (RuntimeException ex) {
                        if (notReady(ex)) {
                            holds.add(key(e.paymentId(), e.cancelSeq()));
                        }
                        throw ex; // 컨테이너 오류 처리기가 정책대로 다시 하거나 DLT 로 보낸다
                    }
                }
                case RETRY_TOPIC -> {
                    try {
                        applyCancel(e);
                    } catch (RuntimeException ex) {
                        if (!notReady(ex)) {
                            throw ex;
                        }
                        holds.add(key(e.paymentId(), e.cancelSeq()));
                        forward(rec, 0);
                    }
                }
                case PARK_NAIVE, PARK -> {
                    try {
                        applyCancel(e);
                    } catch (RuntimeException ex) {
                        if (!notReady(ex)) {
                            throw ex;
                        }
                        holds.add(key(e.paymentId(), e.cancelSeq()));
                        if (o.race()) {
                            awaitQuietly(drained.get(o.paymentId())); // 틈을 벌린다: 승인 등록 · 비우기가 먼저 끝난다
                        }
                        park(e, rec.value());
                        if (policy == Policy.PARK && settlementItemExists(e.paymentId())) {
                            drain(e.paymentId()); // 넣는 사이 승인이 등록됐다. 승인 쪽 비우기는 이 행을 못 봤을 수 있다
                        }
                    }
                }
            }
        }

        void forward(ConsumerRecord<String, String> rec, int stage) {
            long due = System.currentTimeMillis() + RETRY_STAGES_MS[stage];
            var out = new ProducerRecord<String, String>(topic("retry-" + stage), null, rec.key(), rec.value());
            out.headers().add("due", Long.toString(due).getBytes(StandardCharsets.UTF_8));
            template.send(out).join();
        }

        void onRetry(ConsumerRecord<String, String> rec, int stage) {
            Header h = rec.headers().lastHeader("due");
            long due = Long.parseLong(new String(h.value(), StandardCharsets.UTF_8));
            long wait = due - System.currentTimeMillis();
            if (wait > 0) {
                sleepQuietly(wait); // 같은 단계는 지연이 같아 앞 레코드가 늘 먼저 만기다. 이 파티션만 기다린다
            }
            PaymentCanceledEvent e = cancelEvent(rec.value());
            try {
                applyCancel(e);
            } catch (RuntimeException ex) {
                if (!notReady(ex)) {
                    throw ex;
                }
                if (stage + 1 < RETRY_STAGES_MS.length) {
                    forward(rec, stage + 1);
                } else {
                    toDlt(rec);
                }
            }
        }

        void toDlt(ConsumerRecord<String, String> rec) {
            template.send(topic("dlt"), rec.key(), rec.value()).join();
            PaymentCanceledEvent e = cancelEvent(rec.value());
            dlt.add(key(e.paymentId(), e.cancelSeq()));
            lastProgress = System.currentTimeMillis();
        }

        // ---- 순서 밖 커밋 ----

        record Pending(ConsumerRecord<String, String> rec, long nextAt) {
        }

        /** 한 스레드가 KafkaConsumer 하나를 돌린다. 끝난 오프셋을 파티션마다 모아 연속한 앞부분까지만 커밋한다. */
        void oooConsume(int worker) {
            var props = new HashMap<String, Object>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ConsumerConfig.GROUP_ID_CONFIG, "hol-" + tag + "-canceled",
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 50,
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
            Map<org.apache.kafka.common.TopicPartition, java.util.TreeSet<Long>> outstanding = new HashMap<>();
            Map<org.apache.kafka.common.TopicPartition, Long> next = new HashMap<>();
            List<Pending> pending = new ArrayList<>();
            try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<String, String>(props)) {
                consumer.subscribe(List.of(topic("canceled")), new org.apache.kafka.clients.consumer.ConsumerRebalanceListener() {
                    @Override
                    public void onPartitionsRevoked(java.util.Collection<org.apache.kafka.common.TopicPartition> p) {
                    }

                    @Override
                    public void onPartitionsAssigned(java.util.Collection<org.apache.kafka.common.TopicPartition> p) {
                        oooAssigned.addAndGet(p.size());
                    }
                });
                while (!oooStop) {
                    long pollStart = System.nanoTime();
                    var polled = consumer.poll(java.time.Duration.ofMillis(100));
                    if (oooReplaying) {
                        splitPollNs.addAndGet(worker, System.nanoTime() - pollStart);
                    }
                    for (ConsumerRecord<String, String> rec : polled) {
                        var tp = new org.apache.kafka.common.TopicPartition(rec.topic(), rec.partition());
                        next.merge(tp, rec.offset() + 1, Math::max);
                        PaymentCanceledEvent e = cancelEvent(rec.value());
                        if (oooReplaying) {
                            oooConsumedSinceRestart.incrementAndGet();
                            if (appliedAt.containsKey(key(e.paymentId(), e.cancelSeq()))) {
                                replayAlreadyApplied.incrementAndGet(); // 커밋 뒤처짐 때문에 다시 읽은 이미 반영된 취소
                            }
                        } else if (byPayment.get(e.paymentId()).normal()) {
                            maxNormalConsumeDelay.accumulateAndGet(System.currentTimeMillis() - rec.timestamp(), Math::max);
                        }
                        long applyStart = System.nanoTime();
                        boolean applied = tryApply(rec);
                        if (oooReplaying) {
                            long end = System.nanoTime();
                            splitApplyNs.addAndGet(worker, end - applyStart);
                            long sinceT0 = System.currentTimeMillis() - replayT0;
                            splitFirstMs.compareAndSet(worker, 0, sinceT0);
                            splitLastMs.set(worker, sinceT0);
                            splitRecords.incrementAndGet(worker);
                        }
                        if (!applied) {
                            outstanding.computeIfAbsent(tp, k -> new java.util.TreeSet<>()).add(rec.offset());
                            pending.add(new Pending(rec, System.currentTimeMillis() + OOO_RETRY_MS));
                        }
                    }
                    long now = System.currentTimeMillis();
                    for (var it = pending.listIterator(); it.hasNext(); ) {
                        Pending pd = it.next();
                        if (pd.nextAt() > now) {
                            continue;
                        }
                        if (tryApply(pd.rec())) {
                            it.remove();
                            outstanding.get(new org.apache.kafka.common.TopicPartition(pd.rec().topic(), pd.rec().partition()))
                                    .remove(pd.rec().offset());
                        } else {
                            it.set(new Pending(pd.rec(), now + OOO_RETRY_MS));
                        }
                    }
                    Map<org.apache.kafka.common.TopicPartition, org.apache.kafka.clients.consumer.OffsetAndMetadata> commit = new HashMap<>();
                    long lag = 0;
                    for (var en : next.entrySet()) {
                        var out = outstanding.get(en.getKey());
                        long upTo = out == null || out.isEmpty() ? en.getValue() : out.first();
                        lag += en.getValue() - upTo;
                        commit.put(en.getKey(), new org.apache.kafka.clients.consumer.OffsetAndMetadata(upTo));
                    }
                    if (!commit.isEmpty()) {
                        long commitStart = System.nanoTime();
                        consumer.commitSync(commit);
                        if (oooReplaying) {
                            splitCommitNs.addAndGet(worker, System.nanoTime() - commitStart);
                            splitCommits.incrementAndGet(worker);
                        }
                    }
                    oooLag.put(worker, lag);
                    oooPending.put(worker, pending.size());
                    maxCommitLag.accumulateAndGet(oooLag.values().stream().mapToLong(Long::longValue).sum(), Math::max);
                    maxPending.accumulateAndGet(oooPending.values().stream().mapToLong(Integer::longValue).sum(), Math::max);
                }
            } catch (Exception ex) {
                unexpected.incrementAndGet();
                errors.add("ooo-" + worker + " " + rootMessage(ex));
            }
        }

        /** 반영되면 true, 항목이 아직 없으면 false. 그 밖의 실패는 세고 끝난 것으로 둔다(조용히 막히지 않게). */
        boolean tryApply(ConsumerRecord<String, String> rec) {
            PaymentCanceledEvent e = cancelEvent(rec.value());
            try {
                applyCancel(e);
                return true;
            } catch (RuntimeException ex) {
                if (notReady(ex)) {
                    holds.add(key(e.paymentId(), e.cancelSeq()));
                    return false;
                }
                unexpected.incrementAndGet();
                errors.add(rootMessage(ex));
                return true;
            }
        }

        // ---- 보류 표 ----

        boolean settlementItemExists(long paymentId) {
            Integer n = jdbc.queryForObject("select count(*) from settlement_items where payment_id = ?",
                    Integer.class, paymentId);
            return n != null && n > 0;
        }

        void park(PaymentCanceledEvent e, String payload) {
            jdbc.update("insert ignore into hol_parked_cancel(payment_id, cancel_seq, payload, parked_at) "
                    + "values (?, ?, ?, now(6))", e.paymentId(), e.cancelSeq(), payload);
            lastProgress = System.currentTimeMillis();
        }

        /** 그 결제의 보류분을 순번대로 적용하고 지운다. 두 쪽이 동시에 비워도 정산 반영이 순번 가드로 멱등이라 안전하다. */
        void drain(long paymentId) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "select id, payload from hol_parked_cancel where payment_id = ? order by cancel_seq", paymentId);
            for (Map<String, Object> row : rows) {
                applyCancel(cancelEvent((String) row.get("payload")));
                jdbc.update("delete from hol_parked_cancel where id = ?", row.get("id"));
            }
        }

        // ---- 진행 ----

        Result execute() throws Exception {
            createTopics();
            DefaultErrorHandler cancelHandler = switch (policy) {
                case BLOCK -> {
                    var h = new DefaultErrorHandler(new FixedBackOff(200L, FixedBackOff.UNLIMITED_ATTEMPTS));
                    h.setLogLevel(KafkaException.Level.DEBUG);
                    yield h;
                }
                case RETRY_DLT -> {
                    var h = new DefaultErrorHandler((rec, ex) -> {
                        if (notReady(ex)) {
                            toDlt(castRecord(rec));
                        } else {
                            unexpected.incrementAndGet();
                            errors.add(rootMessage(ex));
                        }
                    }, new FixedBackOff(500L, 2L));
                    h.setLogLevel(KafkaException.Level.DEBUG);
                    yield h;
                }
                default -> countingHandler();
            };
            container("confirmed", this::onConfirmed, countingHandler()).start();
            if (policy == Policy.OUT_OF_ORDER) {
                for (int w = 0; w < PARTITIONS; w++) {
                    final int worker = w;
                    Thread t = new Thread(() -> oooConsume(worker), "hol-ooo-" + w);
                    oooThreads.add(t);
                    t.start();
                }
            } else {
                container("canceled", this::onCanceled, cancelHandler).start();
            }
            if (policy == Policy.RETRY_TOPIC) {
                for (int s = 0; s < RETRY_STAGES_MS.length; s++) {
                    final int stage = s;
                    container("retry-" + s, rec -> onRetry(rec, stage), countingHandler()).start();
                }
            }
            awaitAssignment();

            List<Send> sends = timeline(orders, delayMs);
            long start = System.currentTimeMillis();
            long crashAt = policy == Policy.OUT_OF_ORDER && OOO_CRASH ? crashThreshold() : Long.MAX_VALUE;
            for (Send s : sends) {
                if (!crashed && oooLag.values().stream().mapToLong(Long::longValue).sum() >= crashAt) {
                    crashed = true;
                    crashAtMs = System.currentTimeMillis() - start;
                    long paused = System.currentTimeMillis();
                    crashAndReplay(); // 송신을 멈춘 채 끊고 다시 읽는다
                    start += System.currentTimeMillis() - paused; // 멈춘 만큼 남은 시간표를 민다
                }
                long wait = start + s.dueMs() - System.currentTimeMillis();
                if (wait > 0) {
                    Thread.sleep(wait);
                }
                Order o = s.order();
                long now = System.currentTimeMillis();
                if (s.confirmed()) {
                    String v = json.writeValueAsString(new PaymentConfirmedEvent(
                            o.orderNo(), o.paymentId(), o.amount(), Instant.ofEpochMilli(now)));
                    template.send(new ProducerRecord<>(topic("confirmed"), null, now, o.orderNo(), v));
                } else {
                    Cancel c = s.cancel();
                    String v = json.writeValueAsString(new PaymentCanceledEvent(o.orderNo(), o.paymentId(),
                            c.seq(), c.cancelAmount(), c.balance(), c.full(), Instant.ofEpochMilli(now)));
                    producedAt.put(key(o.paymentId(), c.seq()), now);
                    template.send(new ProducerRecord<>(topic("canceled"), null, now, o.orderNo(), v));
                }
            }
            template.flush();
            long lastSend = System.currentTimeMillis();
            if (policy == Policy.OUT_OF_ORDER && OOO_CRASH && !crashed) {
                throw new IllegalStateException("뒤처짐이 문턱 " + crashAt + " 에 닿지 않아 끊지 못함(최대 " + maxCommitLag.get() + ")");
            }
            int totalCancels = (int) orders.stream().mapToLong(o -> o.cancels().size()).sum();

            boolean stalled = false;
            long quiet;
            while (true) {
                int resolved = appliedAt.size() + dlt.size();
                if (resolved >= totalCancels && registered() >= ORDERS) {
                    quiet = System.currentTimeMillis();
                    break;
                }
                if (System.currentTimeMillis() - lastProgress > 20_000) {
                    stalled = true; // 20초 동안 아무것도 진행되지 않았다. 남은 것은 영영 안 풀린다
                    quiet = lastProgress;
                    break;
                }
                Thread.sleep(200);
            }
            containers.forEach(c -> c.stop());
            oooStop = true;
            for (Thread t : oooThreads) {
                t.join(10_000);
            }
            template.destroy();
            return result(totalCancels, lastSend, quiet, stalled);
        }

        /** 커밋 없이 끊긴 순서 밖 소비자를 새로 띄워, 커밋 위치부터 끊긴 순간의 끝 오프셋까지 다시 읽는 데 걸리는 시간. */
        void crashAndReplay() throws Exception {
            crashLag = oooLag.values().stream().mapToLong(Long::longValue).sum();
            oooStop = true; // 루프를 빠져나가 커밋 없이 닫는다. 마지막 커밋은 가장 낮은 미완료 오프셋
            for (Thread t : oooThreads) {
                t.join(10_000);
            }
            oooThreads.clear();
            String group = "hol-" + tag + "-canceled";
            try (AdminClient admin = AdminClient.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(30, TimeUnit.SECONDS);
                Map<org.apache.kafka.common.TopicPartition, org.apache.kafka.clients.admin.OffsetSpec> req = new HashMap<>();
                for (int p = 0; p < PARTITIONS; p++) {
                    req.put(new org.apache.kafka.common.TopicPartition(topic("canceled"), p),
                            org.apache.kafka.clients.admin.OffsetSpec.latest());
                }
                var ends = admin.listOffsets(req).all().get(30, TimeUnit.SECONDS);
                long n = 0;
                for (var en : ends.entrySet()) {
                    var c = committed.get(en.getKey());
                    n += en.getValue().offset() - (c == null ? 0 : c.offset());
                }
                replayRecords = n;
            }
            // #559: 같은 순간의 테스트 JVM → MySQL 왕복(select 1, 200번)
            long[] rtt = new long[200];
            for (int i = 0; i < rtt.length; i++) {
                long a = System.nanoTime();
                jdbc.queryForObject("select 1", Integer.class);
                rtt[i] = (System.nanoTime() - a) / 1000;
            }
            java.util.Arrays.sort(rtt);
            dbRttP50Us = rtt[rtt.length / 2];
            dbRttP90Us = rtt[rtt.length * 9 / 10];
            oooStop = false;
            oooAssigned.set(0);
            oooConsumedSinceRestart.set(0);
            long t0 = System.currentTimeMillis();
            replayT0 = t0;
            oooReplaying = true;
            for (int w = 0; w < PARTITIONS; w++) {
                final int worker = w;
                Thread t = new Thread(() -> oooConsume(worker), "hol-ooo-replay-" + w);
                oooThreads.add(t);
                t.start();
            }
            while (oooAssigned.get() < PARTITIONS) {
                if (System.currentTimeMillis() - t0 > 60_000) {
                    throw new IllegalStateException("재시작한 순서 밖 소비자 배정이 60초 안에 끝나지 않음");
                }
                Thread.sleep(5);
            }
            replayJoinMs = System.currentTimeMillis() - t0;
            while (oooConsumedSinceRestart.get() < replayRecords) {
                if (System.currentTimeMillis() - t0 > 120_000) {
                    throw new IllegalStateException("다시 읽기가 120초 안에 끝나지 않음: " + oooConsumedSinceRestart.get() + "/" + replayRecords);
                }
                Thread.sleep(5);
            }
            replayMs = System.currentTimeMillis() - t0;
            oooReplaying = false;
            lastProgress = System.currentTimeMillis();
        }

        int registered() {
            Integer n = jdbc.queryForObject("select count(*) from settlement_items where order_no like ?",
                    Integer.class, prefix + "%");
            return n == null ? 0 : n;
        }

        void awaitAssignment() throws InterruptedException {
            long deadline = System.currentTimeMillis() + 60_000;
            while (policy == Policy.OUT_OF_ORDER && oooAssigned.get() < PARTITIONS) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("순서 밖 소비자 배정이 60초 안에 끝나지 않음");
                }
                Thread.sleep(100);
            }
            for (var c : containers) {
                while (c.getAssignedPartitions() == null || c.getAssignedPartitions().size() < PARTITIONS) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new IllegalStateException("파티션 배정이 60초 안에 끝나지 않음: " + c.getContainerProperties().getTopics()[0]);
                    }
                    Thread.sleep(100);
                }
            }
        }

        Result result(int totalCancels, long lastSend, long quiet, boolean stalled) {
            Map<Long, Map<String, Object>> items = new HashMap<>();
            for (Map<String, Object> row : jdbc.queryForList(
                    "select payment_id, amount, status from settlement_items where order_no like ?", prefix + "%")) {
                items.put(((Number) row.get("payment_id")).longValue(), row);
            }
            int mismatch = 0;
            int mismatchNormal = 0;
            for (Order o : orders) {
                Map<String, Object> row = items.get(o.paymentId());
                boolean ok;
                if (row == null) {
                    ok = false;
                } else if (o.expectedCanceled()) {
                    ok = "CANCELED".equals(row.get("status"));
                } else {
                    ok = !"CANCELED".equals(row.get("status"))
                            && ((Number) row.get("amount")).longValue() == o.expectedAmount();
                }
                if (!ok) {
                    mismatch++;
                    if (o.normal()) {
                        mismatchNormal++;
                    }
                }
            }
            List<Long> normalLatency = new ArrayList<>();
            for (Order o : orders) {
                if (!o.normal()) {
                    continue;
                }
                for (Cancel c : o.cancels()) {
                    Long a = appliedAt.get(key(o.paymentId(), c.seq()));
                    Long p = producedAt.get(key(o.paymentId(), c.seq()));
                    if (a != null && p != null) {
                        normalLatency.add(a - p);
                    }
                }
            }
            Collections.sort(normalLatency);
            Integer parkedLeft = jdbc.queryForObject(
                    "select count(*) from hol_parked_cancel where payment_id between ? and ?", Integer.class,
                    orders.get(0).paymentId(), orders.get(orders.size() - 1).paymentId());
            int delayedOrders = (int) orders.stream().filter(Order::delayed).count();
            return new Result(policy, delayMs / 1000, ORDERS, totalCancels, delayedOrders, holds.size(),
                    pct(normalLatency, 50), pct(normalLatency, 99),
                    normalLatency.isEmpty() ? -1 : normalLatency.get(normalLatency.size() - 1),
                    maxNormalConsumeDelay.get(), dlt.size(), parkedLeft == null ? 0 : parkedLeft,
                    mismatch, mismatchNormal, quiet - lastSend, stalled, unexpected.get(),
                    errors.stream().limit(3).toList(), maxCommitLag.get(), maxPending.get());
        }
    }

    record Result(Policy policy, long delayS, int orders, int cancels, int delayedOrders, long holds,
                  long p50, long p99, long max, long maxConsumeDelay, int dlt, int parkedLeft,
                  int mismatch, int mismatchNormal, long convergeMs, boolean stalled, long unexpected,
                  List<String> errors, long maxCommitLag, long maxPending) {
        String row() {
            return String.format("| %s | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %s | %s | %s%s |",
                    policy, delayS, holds, p50, p99, max, maxConsumeDelay, dlt, parkedLeft, mismatch,
                    mismatchNormal, convergeMs, unexpected, maxCommitLag < 0 ? "-" : Long.toString(maxCommitLag),
                    maxPending < 0 ? "-" : Long.toString(maxPending), stalled ? "정지" : "수렴",
                    errors.isEmpty() ? "" : " " + errors);
        }
    }

    @Test
    @DisplayName("정책마다 지연 없는 주문의 취소 반영 지연과 정지 상태 불일치를 잰다")
    void measure() throws Exception {
        jdbc.execute("create table if not exists hol_parked_cancel ("
                + "id bigint auto_increment primary key, payment_id bigint not null, cancel_seq int not null, "
                + "payload text not null, parked_at datetime(6) not null, unique key uk_hol_parked (payment_id, cancel_seq))");
        List<Result> results = new ArrayList<>();
        int runNo = 0;
        for (String d : DELAYS.split(",")) {
            for (String p : POLICIES.split(",")) {
                Run run = new Run(Policy.valueOf(p.trim()), Long.parseLong(d.trim()) * 1000, runNo++);
                Result r = run.execute();
                System.out.println("HOL " + r.row());
                if (run.replayRecords >= 0) {
                    System.out.printf("HOL-CRASH | %d | %d | %d | %d | %d | %d | %d | %d | %d |%n", Long.parseLong(d.trim()),
                            run.crashAtMs, run.crashLag, run.replayRecords, run.replayJoinMs, run.replayMs,
                            run.replayMs - run.replayJoinMs, run.replayAlreadyApplied.get(), r.mismatch());
                    // 마지막 레코드를 가장 늦게 처리한 worker 가 다시 읽기 끝을 정한다
                    int crit = 0;
                    for (int w = 1; w < PARTITIONS; w++) {
                        if (run.splitLastMs.get(w) > run.splitLastMs.get(crit)) {
                            crit = w;
                        }
                    }
                    long recs = run.splitRecords.get(crit);
                    long commits = run.splitCommits.get(crit);
                    System.out.printf("HOL-SPLIT | %d | %d | %d | %d | %d | %d | %.1f | %.1f | %.1f | %d | %d | %.0f | %.2f | %d | %d |%n",
                            Long.parseLong(d.trim()), run.replayMs, run.replayJoinMs, crit, run.splitFirstMs.get(crit),
                            run.splitLastMs.get(crit), run.splitApplyNs.get(crit) / 1e6, run.splitCommitNs.get(crit) / 1e6,
                            run.splitPollNs.get(crit) / 1e6, recs, commits,
                            recs == 0 ? 0 : run.splitApplyNs.get(crit) / 1e3 / recs,
                            commits == 0 ? 0 : run.splitCommitNs.get(crit) / 1e6 / commits, run.dbRttP50Us, run.dbRttP90Us);
                }
                results.add(r);
            }
        }
        if (OOO_CRASH) {
            System.out.println("| 지연(s) | 끊은 시점(ms, 송신 시작 기준) | 끊은 순간 뒤처짐 | 다시 읽을 건수(끝 − 커밋) | 재배정(ms) | 다시 읽기 끝(ms) | 재배정 뒤 읽기(ms) | 다시 읽은 것 중 이미 반영 | 정지 상태 불일치 |");
            System.out.println("HOL-SPLIT 열: 지연(s) | 다시 읽기 끝(ms) | 재배정(ms) | 마지막 worker | 그 worker 첫 레코드(ms) | 마지막 레코드(ms) | DB 처리 합(ms) | 커밋 합(ms) | poll 합(ms) | 건수 | 커밋 수 | 건당 DB(µs) | 커밋당(ms) | DB 왕복 p50(µs) | p90(µs)");
        }
        System.out.printf("HOL 조건: 주문 %d, 초당 %d, 파티션 %d, 늦은 승인 %.1f%%, 경합 주문 %d, 재시도 토픽 %s ms%n",
                ORDERS, RATE, PARTITIONS, DELAYED_PCT, RACE_ORDERS, java.util.Arrays.toString(RETRY_STAGES_MS));
        System.out.println("| 정책 | 승인 지연(초) | 보류 발생 | 정상 주문 반영 p50(ms) | p99 | 최대 | 정상 주문 소비 대기 최대 | DLT | 보류 표 잔류 | 불일치 | 그중 정상 주문 | 수렴(ms) | 예상 밖 실패 | 커밋 뒤처짐 최대(레코드) | 메모리 대기 최대 | 끝 |");
        System.out.println("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|");
        results.forEach(r -> System.out.println(r.row()));
        // 조건이 섰다는 증거: 늦은 승인이 실제로 보류를 만들었어야 한다
        assertThat(results).allSatisfy(r -> assertThat(r.holds()).as(r.policy() + " 보류 발생").isPositive());
    }

    // ---- 잡일 ----

    static long pct(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return -1;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    @SuppressWarnings("unchecked")
    static ConsumerRecord<String, String> castRecord(ConsumerRecord<?, ?> rec) {
        return (ConsumerRecord<String, String>) rec;
    }

    static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
