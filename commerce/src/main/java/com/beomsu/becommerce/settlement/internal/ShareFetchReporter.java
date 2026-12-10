package com.beomsu.becommerce.settlement.internal;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.metrics.KafkaMetric;
import org.apache.kafka.common.metrics.MetricsReporter;

/**
 * share consumer 의 {@code fetch-total} 지표 객체를 client id 별로 붙잡아 두는 reporter(#559).
 *
 * <p>준비 신호를 poll 뒤에 {@code consumer.metrics()} 로 읽으면 레코드가 없을 때 poll 대기({@code poll-ms})만큼 늦게 본다.
 * 첫 측정에서 로그의 assignment 보다 1,005~1,014ms 늦었다(예측 500ms 안, 틀림). consumer 는 여러 스레드에서 부를 수
 * 없으므로 지표 객체를 따로 받아 두고 다른 스레드가 값을 읽는다. Kafka 가 이름으로 만들어 쓰므로 public 이고
 * 인자 없는 생성자가 있어야 한다.
 */
public class ShareFetchReporter implements MetricsReporter {

    private static final Map<String, KafkaMetric> FETCH_TOTAL = new ConcurrentHashMap<>();

    private String clientId;

    @Override
    public void configure(Map<String, ?> configs) {
        Object id = configs.get(CommonClientConfigs.CLIENT_ID_CONFIG);
        clientId = id == null ? "" : id.toString();
    }

    @Override
    public void init(List<KafkaMetric> metrics) {
        metrics.forEach(this::metricChange);
    }

    @Override
    public void metricChange(KafkaMetric metric) {
        if (metric.metricName().group().endsWith("fetch-manager-metrics") && metric.metricName().name().equals("fetch-total")) {
            FETCH_TOTAL.put(clientId, metric);
        }
    }

    @Override
    public void metricRemoval(KafkaMetric metric) {
        FETCH_TOTAL.remove(clientId, metric);
    }

    @Override
    public void close() {
        FETCH_TOTAL.remove(clientId);
    }

    /** 그 client 가 ShareFetch 응답을 한 번이라도 받았나. assignment 를 받아야 ShareFetch 를 보낸다 */
    static boolean fetched(String clientId) {
        KafkaMetric m = FETCH_TOTAL.get(clientId);
        return m != null && m.metricValue() instanceof Number v && v.doubleValue() > 0;
    }
}
