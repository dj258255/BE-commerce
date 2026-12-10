package com.beomsu.becommerce.settlement.internal;

import org.apache.kafka.clients.consumer.AcknowledgeType;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaShareConsumer;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicIdPartition;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 공유 그룹(KIP-932) 지급 소비자. 별도 JVM 으로 떠서 테스트 JVM 이 얼리거나 재울 수 있다(#553).
 *
 * <p>공유 그룹에는 세대 번호가 없고 원문도 프로토콜 수준 펜싱이 없다고 적는다("intentionally no fencing").
 * 그래서 펜싱 토큰은 우리 DB 선점 행이 만든다. 처음 선점은 1, 임대가 끝난 행을 인수할 때마다 1씩 올린다.
 * API 쪽 토큰 확인은 소비자 그룹 실험(ADR-092)과 같다.
 *
 * <p>층: S0 없음, S3 DB 토큰 + API 토큰 확인, S7 S3 + 인수 때 조회.
 *
 * <p>인자: bootstrap topic group me layer jdbcUrl user pass apiBase leaseMs [ackMode]
 *
 * <p>확인 방식(#555): SYNC1 한 건 획득 · 건마다 commitSync(#553 기본), IMPLICIT1 한 건 획득 · 확인은 다음 poll 에 실어 보냄,
 * BATCH10 열 건까지 획득 · 건마다 acknowledge 후 poll 마다 commitSync 한 번.
 * 배치마다 구간 시간을 TBATCH 줄로 남긴다(poll · db · bank · hooks · ack, 마이크로초).
 */
public final class PayoutShareConsumerMain {

    static String api;
    static String me;
    static String layer;
    static long leaseMs;
    static Connection db;
    static final long PID = ProcessHandle.current().pid();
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
        leaseMs = Long.parseLong(a[9]);
        String ackMode = a.length > 10 ? a[10] : "SYNC1";
        boolean implicit = "IMPLICIT1".equals(ackMode);
        int maxRecords = "BATCH10".equals(ackMode) ? 10 : 1;

        Map<String, Object> props = new HashMap<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG, group,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                // SYNC1 · IMPLICIT1 은 한 번에 한 건만 잠근다(얼린 좀비가 붙잡는 건 한 건뿐). BATCH10 은 열 건까지
                "share.acknowledgement.mode", implicit ? "implicit" : "explicit",
                "share.acquire.mode", "record_limit",
                ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxRecords));
        // 빈 시간 원인 실험: 브로커가 기다려 줄 수 있는 상한(ShareFetch MaxWaitMs). 주지 않으면 클라이언트 기본값 500
        String fetchWait = System.getProperty("zb.fetch.max.wait.ms");
        if (fetchWait != null) {
            props.put(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, Integer.parseInt(fetchWait));
        }
        System.out.println("ACKMODE " + ackMode + " implicit=" + implicit + " maxRecords=" + maxRecords + " fetchMaxWait=" + fetchWait);
        long lastEnd = -1; // 앞 배치가 끝난 시각. 첫 레코드 전(생산 전 대기)은 빈 시간에 넣지 않는다
        int batches = 0;
        try (KafkaShareConsumer<String, String> consumer = new KafkaShareConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            event("subscribed", 1);
            while (true) {
                ConsumerRecords<String, String> records;
                long p0 = System.nanoTime();
                try {
                    records = consumer.poll(Duration.ofMillis(200));
                } catch (WakeupException e) {
                    continue;
                }
                long pollNs = System.nanoTime() - p0;
                if (records.isEmpty()) {
                    if (lastEnd >= 0) {
                        System.out.println("EPOLL us=" + pollNs / 1000);
                    }
                    continue;
                }
                long idleUs = lastEnd < 0 ? -1 : (p0 - lastEnd) / 1000;
                tBank = 0;
                tHooks = 0;
                tDb = 0;
                long ackNs = 0;
                long b0 = System.nanoTime();
                for (ConsumerRecord<String, String> rec : records) {
                    Optional<Short> dc = rec.deliveryCount();
                    System.out.println("PROC t=" + System.currentTimeMillis() + " " + rec.key() + " part=" + rec.partition() + " off=" + rec.offset()
                            + " deliveryCount=" + dc.map(String::valueOf).orElse("?"));
                    if (dc.isPresent() && dc.get() > 1) {
                        event("redelivered", 1);
                    }
                    try {
                        process(rec.key());
                        if (!implicit) {
                            consumer.acknowledge(rec, AcknowledgeType.ACCEPT);
                        }
                    } catch (Exception e) {
                        event("error:" + e.getClass().getSimpleName(), 1);
                        if (!implicit) {
                            consumer.acknowledge(rec, AcknowledgeType.RELEASE);
                        }
                    }
                    if (implicit || maxRecords > 1) {
                        continue; // IMPLICIT1 은 다음 poll 이, BATCH10 은 배치 끝의 commitSync 가 확인을 보낸다
                    }
                    long a0 = System.nanoTime();
                    Map<TopicIdPartition, Optional<KafkaException>> res;
                    try {
                        res = consumer.commitSync(Duration.ofSeconds(10));
                    } catch (KafkaException e) {
                        event("ackFail", 1);
                        System.out.println("ACKFAIL " + rec.key() + " " + e.getClass().getSimpleName() + " " + e.getMessage());
                        continue;
                    } finally {
                        ackNs += System.nanoTime() - a0;
                    }
                    // 오류가 없어도 결과를 남긴다. 늦은 확인이 거절되는지, 아예 보내지지 않는지(빈 맵)를 가르기 위해
                    System.out.println("ACKRES t=" + System.currentTimeMillis() + " " + rec.key() + " deliveryCount=" + dc.map(String::valueOf).orElse("?")
                            + " partitions=" + res.size() + " errors=" + res.values().stream().filter(Optional::isPresent).count());
                    for (Optional<KafkaException> r : res.values()) {
                        if (r.isPresent()) {
                            // 잠금이 끝난 뒤의 늦은 확인. 원문은 INVALID_RECORD_STATE 로 거절한다고 적는다. 돈은 이미 나갔다
                            event("ackFail", 1);
                            System.out.println("ACKFAIL " + rec.key() + " " + r.get().getClass().getSimpleName() + " "
                                    + r.get().getMessage());
                        }
                    }
                }
                if (!implicit && maxRecords > 1) {
                    long a0 = System.nanoTime();
                    try {
                        Map<TopicIdPartition, Optional<KafkaException>> res = consumer.commitSync(Duration.ofSeconds(10));
                        long errs = res.values().stream().filter(Optional::isPresent).count();
                        if (errs > 0) {
                            event("ackFail", (int) errs);
                        }
                    } catch (KafkaException e) {
                        event("ackFail", 1);
                    }
                    ackNs += System.nanoTime() - a0;
                }
                long batchNs = System.nanoTime() - b0;
                System.out.println("TBATCH n=" + records.count() + " poll=" + pollNs / 1000 + " db=" + tDb / 1000
                        + " bank=" + tBank / 1000 + " hooks=" + tHooks / 1000 + " ack=" + ackNs / 1000
                        + " batch=" + batchNs / 1000 + " idle=" + idleUs);
                lastEnd = System.nanoTime();
                if (++batches % 10 == 0) {
                    // 클라이언트가 본 ShareFetch 왕복. 브로커 대기열 시간과 맞춰 보기 위해
                    StringBuilder sb = new StringBuilder("CMETRIC batches=" + batches);
                    consumer.metrics().forEach((name, metric) -> {
                        String n = name.name();
                        if (name.group().contains("fetch-manager") && (n.equals("fetch-latency-avg") || n.equals("fetch-latency-max")
                                || n.equals("fetch-total") || n.equals("records-per-request-avg"))) {
                            sb.append(' ').append(n).append('=').append(metric.metricValue());
                        }
                    });
                    System.out.println(sb);
                }
            }
        }
    }

    static void process(String id) throws Exception {
        if ("S0".equals(layer)) {
            at(id, "BEFORE_CLAIM");
            at(id, "BETWEEN_CHECK_AND_CALL");
            call("/pay?id=" + enc(id));
            at(id, "AFTER_CALL");
            return;
        }
        at(id, "BEFORE_CLAIM");
        String[] c;
        while (true) {
            long d0 = System.nanoTime();
            c = claim(id);
            tDb += System.nanoTime() - d0;
            if (!"WAIT".equals(c[0])) {
                break;
            }
            Thread.sleep(Math.max(50, Long.parseLong(c[1])));
        }
        String kind = c[0];
        if ("DONE".equals(kind)) {
            return;
        }
        int token = Integer.parseInt(c[1]);
        if ("S7".equals(layer) && "TOOK_OVER".equals(kind) && "true".equals(call("/lookup?id=" + enc(id)))) {
            event("lookupSaved", 1);
            markDone(id, token);
            return;
        }
        long d1 = System.nanoTime();
        Integer epoch = epochOf(id);
        tDb += System.nanoTime() - d1;
        if (epoch == null || epoch != token) {
            event("fencedByUs", 1);
            return;
        }
        at(id, "BETWEEN_CHECK_AND_CALL");
        call("/pay?id=" + enc(id) + "&token=" + token);
        at(id, "AFTER_CALL");
        long d2 = System.nanoTime();
        markDone(id, token);
        tDb += System.nanoTime() - d2;
    }

    static void at(String id, String pos) throws Exception {
        String r = call("/at?id=" + enc(id) + "&pos=" + pos + "&pid=" + PID + "&me=" + me);
        if (r.startsWith("sleep:")) {
            Thread.sleep(Long.parseLong(r.substring(6)));
        }
        if (!"no".equals(r)) {
            call("/woke?id=" + enc(id) + "&me=" + me);
        }
    }

    /** 결과: {종류, 토큰 또는 대기ms}. 종류는 FRESH · TOOK_OVER · WAIT · DONE. */
    static String[] claim(String id) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return claimOnce(id);
            } catch (SQLException e) {
                db.rollback();
                if (attempt >= 20 || (e.getErrorCode() != 1213 && e.getErrorCode() != 1205)) {
                    throw e;
                }
                Thread.sleep(20);
            }
        }
    }

    static String[] claimOnce(String id) throws SQLException {
        db.setAutoCommit(false);
        try {
            long now = System.currentTimeMillis();
            try (PreparedStatement ins = db.prepareStatement("insert ignore into zb_claim(payout_id, epoch, owner, lease_until, status) "
                    + "values (?, 1, ?, ?, 'CLAIMED')")) {
                ins.setString(1, id);
                ins.setString(2, me);
                ins.setLong(3, now + leaseMs);
                if (ins.executeUpdate() == 1) {
                    db.commit();
                    return new String[] {"FRESH", "1"};
                }
            }
            int epoch;
            String owner;
            long leaseUntil;
            String status;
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
            } else if (leaseUntil > now) {
                out = new String[] {"WAIT", Long.toString(leaseUntil - now)};
            } else {
                // 임대가 끝났다: 앞 주인이 얼었거나 죽었다고 보고 토큰을 하나 올려 가져간다
                int next = epoch + 1;
                try (PreparedStatement up = db.prepareStatement(
                        "update zb_claim set epoch = ?, owner = ?, lease_until = ? where payout_id = ?")) {
                    up.setInt(1, next);
                    up.setString(2, me);
                    up.setLong(3, now + leaseMs);
                    up.setString(4, id);
                    up.executeUpdate();
                }
                event("takeHigher", 1);
                System.out.println("TOOK " + id + " from=" + owner + ":" + epoch + " to=" + me + ":" + next);
                out = new String[] {"TOOK_OVER", Integer.toString(next)};
            }
            db.commit();
            return out;
        } finally {
            db.setAutoCommit(true);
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

    static void markDone(String id, int token) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("update zb_claim set status = 'DONE' where payout_id = ? and epoch = ?")) {
            p.setString(1, id);
            p.setInt(2, token);
            p.executeUpdate();
        }
    }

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

    private PayoutShareConsumerMain() {
    }
}
