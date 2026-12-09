package com.beomsu.becommerce.settlement.internal;

import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link PayoutZombieFreezeExperimentTest} 가 띄우는 소비자 프로세스(#551).
 *
 * <p>프로세스를 통째로 얼리려면(SIGSTOP, docker pause 와 같은 효과) 소비자가 테스트 JVM 밖에 있어야 한다. 지급 API ·
 * 좀비 판정 · 이벤트 기록은 테스트 JVM 의 HTTP 서버가 쥐고, 이 프로세스는 Kafka 와 MySQL 만 직접 만진다.
 * 처리 로직(L0 · L3 · L7, 선점 · 임대 · 세대 검사 · 넘겨받을 때 조회)은 {@link PayoutZombieExperimentTest} 와 같다.
 *
 * <p>인자: bootstrap topic group me layer jdbcUrl user pass apiBase pollIntervalMs leaseMs sessionTimeoutMs staticMember
 * [protocol]. protocol 이 consumer 면 새 그룹 프로토콜(KIP-848)로 붙는다(#553). 이때 세션 · 하트비트는 클라이언트에서
 * 설정할 수 없어(ConfigException) 테스트 JVM 이 그룹 설정으로 건다. {@code generationId()} 는 멤버 에포크가 된다.
 */
public final class PayoutZombieConsumerMain {

    static String api;
    static String me;
    static String layer;
    static long leaseMs;
    static Connection db;
    static final long PID = ProcessHandle.current().pid();
    // 구간 시간(#555): 공유 그룹 소비자와 같은 TBATCH 줄을 남긴다
    static long tBank;
    static long tHooks;
    static long tDb;

    public static void main(String[] a) throws Exception {
        String bootstrap = a[0];
        String topic = a[1];
        String group = a[2];
        me = a[3];
        layer = a[4];
        db = DriverManager.getConnection(a[5], a[6], a[7]);
        api = a[8];
        int pollIntervalMs = Integer.parseInt(a[9]);
        leaseMs = Long.parseLong(a[10]);
        int sessionTimeoutMs = Integer.parseInt(a[11]);
        boolean staticMember = Boolean.parseBoolean(a[12]);
        boolean consumerProtocol = a.length > 13 && "consumer".equals(a[13]);

        Map<String, Object> props = new HashMap<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG, group,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1,
                ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, pollIntervalMs,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        if (consumerProtocol) {
            props.put("group.protocol", "consumer");
        } else {
            props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, sessionTimeoutMs);
            props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, Math.min(3_000, sessionTimeoutMs / 4));
        }
        if (staticMember) {
            props.put(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG, group + "-" + me);
        }
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> p) {
                    if (!p.isEmpty()) {
                        event("revoked", p.size());
                    }
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> p) {
                    event("assigned", p.size());
                }

                @Override
                public void onPartitionsLost(Collection<TopicPartition> p) {
                    if (!p.isEmpty()) {
                        event("lost", p.size());
                    }
                }
            });
            while (true) {
                org.apache.kafka.clients.consumer.ConsumerRecords<String, String> records;
                long p0 = System.nanoTime();
                try {
                    records = consumer.poll(Duration.ofMillis(200));
                } catch (WakeupException | RebalanceInProgressException e) {
                    continue;
                }
                long pollNs = System.nanoTime() - p0;
                if (records.isEmpty()) {
                    continue;
                }
                tBank = 0;
                tHooks = 0;
                tDb = 0;
                long ackNs = 0;
                long b0 = System.nanoTime();
                for (ConsumerRecord<String, String> rec : records) {
                    int generation = consumer.groupMetadata().generationId();
                    TopicPartition tp = new TopicPartition(rec.topic(), rec.partition());
                    System.out.println("PROC " + rec.key() + " part=" + rec.partition() + " off=" + rec.offset() + " gen=" + generation);
                    try {
                        process(rec.key(), generation);
                    } catch (Exception e) {
                        event("error:" + e.getClass().getSimpleName(), 1);
                        consumer.seek(tp, rec.offset());
                        continue;
                    }
                    long a0 = System.nanoTime();
                    try {
                        consumer.commitSync(Map.of(tp, new OffsetAndMetadata(rec.offset() + 1)));
                    } catch (CommitFailedException | RebalanceInProgressException e) {
                        event("commitFail", 1); // 쫓겨났거나 세대를 잃은 소비자의 커밋. 돈은 이미 나갔다
                        System.out.println("COMMITFAIL " + rec.key() + " gen=" + generation + " " + e.getClass().getSimpleName());
                    } catch (org.apache.kafka.common.KafkaException e) {
                        // 새 프로토콜에서 커밋이 다른 예외로 거절되는지 본다(KIP-1251 의 지나친 펜싱)
                        event("commitFail", 1);
                        System.out.println("COMMITFAIL " + rec.key() + " gen=" + generation + " " + e.getClass().getSimpleName());
                    } finally {
                        ackNs += System.nanoTime() - a0;
                    }
                }
                System.out.println("TBATCH n=" + records.count() + " poll=" + pollNs / 1000 + " db=" + tDb / 1000
                        + " bank=" + tBank / 1000 + " hooks=" + tHooks / 1000 + " ack=" + ackNs / 1000
                        + " batch=" + (System.nanoTime() - b0) / 1000);
            }
        }
    }

    // ---- 처리: PayoutZombieExperimentTest 와 같은 규칙 ----

    static void process(String id, int generation) throws Exception {
        if ("L0".equals(layer)) {
            at(id, "BEFORE_CLAIM");
            at(id, "BETWEEN_CHECK_AND_CALL");
            call("/pay?id=" + enc(id));
            at(id, "AFTER_CALL");
            return;
        }
        at(id, "BEFORE_CLAIM");
        String kind;
        while (true) {
            long d0 = System.nanoTime();
            String[] c = claim(id, generation);
            tDb += System.nanoTime() - d0;
            kind = c[0];
            if (!"WAIT".equals(kind)) {
                break;
            }
            Thread.sleep(Math.max(50, Long.parseLong(c[1])));
        }
        if ("DONE".equals(kind) || "STALE".equals(kind)) {
            if ("STALE".equals(kind)) {
                event("fencedByUs", 1);
            }
            return;
        }
        if ("L7".equals(layer) && "TOOK_OVER".equals(kind) && "true".equals(call("/lookup?id=" + enc(id)))) {
            event("lookupSaved", 1); // 앞 주인이 이미 지급했다
            markDone(id, generation);
            return;
        }
        long d1 = System.nanoTime();
        Integer epoch = epochOf(id);
        tDb += System.nanoTime() - d1;
        if (epoch == null || epoch != generation) {
            event("fencedByUs", 1);
            return;
        }
        at(id, "BETWEEN_CHECK_AND_CALL");
        call("/pay?id=" + enc(id) + "&token=" + generation);
        at(id, "AFTER_CALL");
        long d2 = System.nanoTime();
        markDone(id, generation);
        tDb += System.nanoTime() - d2;
    }

    /** 좀비 자리에 왔다고 알린다. 테스트 JVM 이 이 프로세스를 얼리거나(STOP) 잠들라고(SLEEP) 답한다. */
    static void at(String id, String pos) throws Exception {
        String r = call("/at?id=" + enc(id) + "&pos=" + pos + "&pid=" + PID + "&me=" + me);
        if (r.startsWith("sleep:")) {
            Thread.sleep(Long.parseLong(r.substring(6)));
        }
        if (!"no".equals(r)) {
            call("/woke?id=" + enc(id) + "&me=" + me);
        }
    }

    static String[] claim(String id, int generation) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return claimOnce(id, generation);
            } catch (SQLException e) {
                db.rollback();
                if (attempt >= 20 || (e.getErrorCode() != 1213 && e.getErrorCode() != 1205)) {
                    throw e;
                }
                Thread.sleep(20);
            }
        }
    }

    static String[] claimOnce(String id, int generation) throws SQLException {
        db.setAutoCommit(false);
        try {
            long now = System.currentTimeMillis();
            try (PreparedStatement ins = db.prepareStatement("insert ignore into zb_claim(payout_id, epoch, owner, lease_until, status) "
                    + "values (?,?,?,?, 'CLAIMED')")) {
                ins.setString(1, id);
                ins.setInt(2, generation);
                ins.setString(3, me);
                ins.setLong(4, now + leaseMs);
                if (ins.executeUpdate() == 1) {
                    db.commit();
                    return new String[] {"FRESH", "0"};
                }
            }
            String status;
            int epoch;
            String owner;
            long leaseUntil;
            try (PreparedStatement sel = db.prepareStatement(
                    "select epoch, owner, lease_until, status from zb_claim where payout_id = ? for update")) {
                sel.setString(1, id);
                try (ResultSet rs = sel.executeQuery()) {
                    rs.next();
                    epoch = rs.getInt(1);
                    owner = rs.getString(2);
                    leaseUntil = rs.getLong(3);
                    status = rs.getString(4);
                }
            }
            String[] out;
            if ("DONE".equals(status)) {
                out = new String[] {"DONE", "0"};
            } else if (epoch > generation) {
                out = new String[] {"STALE", "0"};
            } else if (me.equals(owner) && epoch == generation) {
                update("update zb_claim set lease_until = ? where payout_id = ?", now + leaseMs, id);
                out = new String[] {"MINE", "0"};
            } else if (leaseUntil > now) {
                out = new String[] {"WAIT", Long.toString(leaseUntil - now)};
            } else {
                try (PreparedStatement up = db.prepareStatement(
                        "update zb_claim set epoch = ?, owner = ?, lease_until = ? where payout_id = ?")) {
                    // 인수할 때 앞 주인 토큰과 같은 값으로 가져가면 좀비가 깨어나 확인을 통과한다(#553)
                    event(epoch == generation ? "takeEqual" : "takeHigher", 1);
                    System.out.println("TOOK " + id + " from=" + owner + ":" + epoch + " to=" + me + ":" + generation);
                    up.setInt(1, generation);
                    up.setString(2, me);
                    up.setLong(3, now + leaseMs);
                    up.setString(4, id);
                    up.executeUpdate();
                }
                out = new String[] {"TOOK_OVER", "0"};
            }
            db.commit();
            return out;
        } finally {
            db.setAutoCommit(true);
        }
    }

    static void update(String sql, long v, String id) throws SQLException {
        try (PreparedStatement p = db.prepareStatement(sql)) {
            p.setLong(1, v);
            p.setString(2, id);
            p.executeUpdate();
        }
    }

    static Integer epochOf(String id) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("select epoch from zb_claim where payout_id = ?")) {
            p.setString(1, id);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    static void markDone(String id, int generation) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("update zb_claim set status = 'DONE' where payout_id = ? and epoch = ?")) {
            p.setString(1, id);
            p.setInt(2, generation);
            p.executeUpdate();
        }
    }

    // ---- 테스트 JVM 과의 통신 ----

    static void event(String type, int n) {
        try {
            call("/event?type=" + enc(type) + "&me=" + me + "&n=" + n);
        } catch (Exception ignored) {
            // 기록 실패는 결과에서 빠질 뿐 처리를 막지 않는다
        }
    }

    static String call(String path) throws Exception {
        long h0 = System.nanoTime();
        try {
            return call0(path);
        } finally {
            long d = System.nanoTime() - h0;
            if (path.startsWith("/pay")) {
                tBank += d;
            } else {
                tHooks += d;
            }
        }
    }

    static String call0(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(api + path).toURL().openConnection();
        c.setConnectTimeout(5_000);
        c.setReadTimeout(180_000);
        try (InputStream in = c.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private PayoutZombieConsumerMain() {
    }
}
