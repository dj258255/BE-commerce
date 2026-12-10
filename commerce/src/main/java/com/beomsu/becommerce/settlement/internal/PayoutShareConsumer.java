package com.beomsu.becommerce.settlement.internal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.AcknowledgeType;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaShareConsumer;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * 지급 지시 share group consumer(#559, ADR-094).
 *
 * <p>설정은 ADR-094 의 결정 그대로다. explicit ack · record_limit · {@code max.poll.records=1} 로 한 건씩 받아
 * 처리 결과에 따라 ACCEPT 나 RELEASE 를 보내고 바로 {@code commitSync} 한다. implicit 는 commit 없이 poll 만 해도
 * 받은 레코드를 모두 성공으로 ack 해서 실패한 지시를 돌려줄 자리가 없다.
 *
 * <p><b>준비 상태</b>: share consumer 는 {@code subscribe()} 직후 첫 heartbeat 에서 빈 assignment 를 받고
 * 다음 heartbeat(기본 5초)에서 partition 을 받는다(#557). assignment 를 묻는 API 도 배정 partition 수 지표도 없다.
 * consumer 는 assignment 를 받아야 ShareFetch 를 보내므로 fetch 지표 {@code fetch-total} 이 0 보다 커진 때를
 * 준비로 본다. 지표는 {@link ShareFetchReporter} 로 받아 poll 과 떼어 읽는다(#559 통합 테스트가 로그의 assignment 시각과 견준다).
 */
class PayoutShareConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PayoutShareConsumer.class);

    private final String bootstrap;
    private final PayoutDispatchProperties props;
    private final PayoutDispatcher dispatcher;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meters;
    private final String instanceId = "payout-" + UUID.randomUUID().toString().substring(0, 8);

    private final List<Worker> workers = new ArrayList<>();
    private final AtomicInteger ready = new AtomicInteger();
    private volatile boolean running;
    private volatile long startedAt;

    PayoutShareConsumer(String bootstrap, PayoutDispatchProperties props, PayoutDispatcher dispatcher,
                        ObjectMapper objectMapper, MeterRegistry meters) {
        this.bootstrap = bootstrap;
        this.props = props;
        this.dispatcher = dispatcher;
        this.objectMapper = objectMapper;
        this.meters = meters;
        meters.gauge("settlement.payout.consumer.ready", ready);
    }

    @Override
    public void start() {
        configureGroup();
        running = true;
        startedAt = System.currentTimeMillis();
        for (int i = 0; i < props.consumers(); i++) {
            Worker w = new Worker(instanceId + "-" + i);
            workers.add(w);
            Thread t = new Thread(w, "payout-share-" + i);
            t.setDaemon(true);
            t.start();
        }
        Thread watch = new Thread(this::watchReadiness, "payout-share-ready");
        watch.setDaemon(true);
        watch.start();
        log.info("[payout-dispatch] share consumer {}개 시작 group={} topic={}", props.consumers(), props.groupId(),
                PayoutDispatchRequested.TOPIC);
    }

    /**
     * 준비 신호를 poll 과 떼어 50ms 마다 본다. poll 뒤에 보면 레코드가 없을 때 poll 대기만큼 늦는다(#559 첫 측정 약 1초).
     * 모든 consumer 가 준비되면 끝난다. 다시 합류(재시작)는 이 신호로 보지 않는다. 처음 일을 받을 수 있게 된 때만 센다
     */
    private void watchReadiness() {
        Timer wait = meters.timer("settlement.payout.consumer.assignment.wait");
        List<Worker> pending = new ArrayList<>(workers);
        while (running && !pending.isEmpty()) {
            for (var it = pending.iterator(); it.hasNext(); ) {
                Worker w = it.next();
                long subscribedAt = w.subscribedAt;
                if (subscribedAt > 0 && ShareFetchReporter.fetched(w.consumerId)) {
                    long now = System.currentTimeMillis();
                    w.readyAt.set(now);
                    ready.incrementAndGet();
                    wait.record(Duration.ofMillis(now - subscribedAt));
                    log.info("[payout-dispatch] {} 준비됨(assignment 뒤 첫 ShareFetch 응답) subscribe 뒤 {}ms", w.consumerId,
                            now - subscribedAt);
                    it.remove();
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 토픽과 group 설정을 consumer 보다 먼저 맞춘다.
     * <ul>
     *   <li>토픽이 없으면 consumer 는 assignment 를 못 받아 준비가 되지 않는다. 첫 지시 요청이 토픽을 자동으로
     *       만들 때까지 기다리게 두지 않고 여기서 만든다</li>
     *   <li>share group 은 기본으로 가장 최근 위치부터 읽는다({@code share.auto.offset.reset=latest}). 그러면
     *       consumer 가 처음 합류하기 전에 나간 지시 요청을 건너뛴다. group 설정으로 earliest 를 건다</li>
     * </ul>
     */
    private void configureGroup() {
        ConfigResource group = new ConfigResource(ConfigResource.Type.GROUP, props.groupId());
        var ops = List.of(new AlterConfigOp(new ConfigEntry("share.auto.offset.reset", "earliest"), AlterConfigOp.OpType.SET));
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap))) {
            try {
                admin.createTopics(List.of(new NewTopic(PayoutDispatchRequested.TOPIC, Optional.of(props.topicPartitions()),
                        Optional.empty()))).all().get(30, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof TopicExistsException)) {
                    throw e;
                }
            }
            admin.incrementalAlterConfigs(Map.of(group, ops)).all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("지급 지시 토픽 · share group 설정(share.auto.offset.reset=earliest)을 못 맞췄다", e);
        }
    }

    @Override
    public void stop() {
        running = false;
        workers.forEach(Worker::wakeup);
        workers.clear();
        ready.set(0);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    int readyConsumers() {
        return ready.get();
    }

    int totalConsumers() {
        return props.consumers();
    }

    long sinceStartMs() {
        return startedAt == 0 ? 0 : System.currentTimeMillis() - startedAt;
    }

    /** worker 순서대로 consumer(client) id */
    List<String> consumerIds() {
        return workers.stream().map(w -> w.consumerId).toList();
    }

    /** 준비가 된 consumer 마다 그 시각(epoch ms). 아직이면 0. 테스트가 로그의 assignment 시각과 견준다 */
    List<Long> readyAt() {
        return workers.stream().map(w -> w.readyAt.get()).toList();
    }

    private final class Worker implements Runnable {

        private final String consumerId;
        private final AtomicLong readyAt = new AtomicLong();
        private volatile long subscribedAt;
        private volatile KafkaShareConsumer<String, String> consumer;

        Worker(String consumerId) {
            this.consumerId = consumerId;
        }

        void wakeup() {
            var c = consumer;
            if (c != null) {
                c.wakeup();
            }
        }

        @Override
        public void run() {
            Map<String, Object> config = Map.ofEntries(
                    Map.entry(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, props.fetchMaxWaitMs()),
                    Map.entry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap),
                    Map.entry(ConsumerConfig.GROUP_ID_CONFIG, props.groupId()),
                    Map.entry(ConsumerConfig.CLIENT_ID_CONFIG, consumerId),
                    Map.entry(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class),
                    Map.entry(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class),
                    Map.entry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1),
                    Map.entry("share.acknowledgement.mode", "explicit"),
                    Map.entry("share.acquire.mode", "record_limit"),
                    // 준비 신호용. 기본 JmxReporter 를 함께 둔다(이 설정을 주면 기본값을 덮는다)
                    Map.entry(ConsumerConfig.METRIC_REPORTER_CLASSES_CONFIG,
                            "org.apache.kafka.common.metrics.JmxReporter," + ShareFetchReporter.class.getName()));
            Counter redelivered = meters.counter("settlement.payout.dispatch.redelivered");
            try (KafkaShareConsumer<String, String> c = new KafkaShareConsumer<>(config)) {
                consumer = c;
                c.subscribe(List.of(PayoutDispatchRequested.TOPIC));
                subscribedAt = System.currentTimeMillis();
                while (running) {
                    ConsumerRecords<String, String> records = c.poll(Duration.ofMillis(props.pollMs()));
                    for (ConsumerRecord<String, String> r : records) {
                        if (r.deliveryCount().orElse((short) 1) > 1) {
                            redelivered.increment();
                        }
                        c.acknowledge(r, handle(r));
                    }
                    if (!records.isEmpty()) {
                        c.commitSync();
                    }
                }
            } catch (WakeupException e) {
                if (running) {
                    log.error("[payout-dispatch] {} 예상 못 한 wakeup", consumerId, e);
                }
            } catch (RuntimeException e) {
                log.error("[payout-dispatch] {} consumer 가 멈췄다", consumerId, e);
            } finally {
                if (readyAt.get() != 0) {
                    ready.decrementAndGet();
                }
                consumer = null;
            }
        }

        private AcknowledgeType handle(ConsumerRecord<String, String> r) {
            long settlementId;
            try {
                JsonNode node = objectMapper.readTree(r.value());
                settlementId = node.get("settlementId").asLong();
            } catch (Exception e) {
                log.error("[payout-dispatch] 읽을 수 없는 레코드를 버림 offset={} value={}", r.offset(), r.value(), e);
                return AcknowledgeType.REJECT;
            }
            try {
                PayoutDispatcher.Outcome outcome = dispatcher.dispatch(settlementId, consumerId);
                meters.counter("settlement.payout.dispatch", "outcome", outcome.name()).increment();
                return outcome.done ? AcknowledgeType.ACCEPT : AcknowledgeType.RELEASE;
            } catch (RuntimeException e) {
                // DB 장애 등. 다시 배달받아 처음부터 한다(선점 행이 상태를 쥐고 있다)
                log.error("[payout-dispatch] 처리 실패, 다시 배달을 기다림 settlement={}", settlementId, e);
                meters.counter("settlement.payout.dispatch", "outcome", "ERROR").increment();
                return AcknowledgeType.RELEASE;
            }
        }
    }
}
