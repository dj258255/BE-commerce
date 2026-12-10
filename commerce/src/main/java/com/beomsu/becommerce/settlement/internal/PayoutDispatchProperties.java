package com.beomsu.becommerce.settlement.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 지급 지시 share group 경로 설정(#559, ADR-094). {@code mode=share-group} 일 때만 읽는다.
 *
 * @param mode           admin(기본, 지금처럼 어드민 확정만) | share-group
 * @param groupId        share group 이름
 * @param consumers      인스턴스 하나가 띄우는 share consumer 수. partition 보다 많아도 된다
 * @param topicPartitions 토픽이 없을 때 만들 partition 수. share group 은 consumer 수를 partition 에 묶지 않는다
 * @param leaseMs        선점 lease. 레코드 lock(브로커 {@code share.record.lock.duration.ms}, 기본 30초)보다 짧아야
 *                       lock 이 풀려 다시 배달된 레코드를 받은 쪽이 넘겨받을 수 있다
 * @param pollMs         poll 대기
 * @param fetchMaxWaitMs 브로커가 빈 ShareFetch 를 붙잡는 시간(Kafka 기본 500). 준비 신호가 assignment 보다 이만큼 늦다
 * @param intervalMs     지급일이 된 정산을 찾는 주기
 * @param bank           fake(메모리 가짜 은행)만 있다
 * @param fakeLatencyMs  가짜 은행 응답 지연
 */
@ConfigurationProperties("app.settlement.payout.dispatch")
record PayoutDispatchProperties(String mode, String groupId, int consumers, int topicPartitions, long leaseMs, long pollMs,
                                int fetchMaxWaitMs, long intervalMs, String bank, long fakeLatencyMs) {

    PayoutDispatchProperties {
        mode = mode == null ? "admin" : mode;
        groupId = groupId == null ? "settlement-payout-dispatch" : groupId;
        consumers = consumers <= 0 ? 1 : consumers;
        topicPartitions = topicPartitions <= 0 ? 1 : topicPartitions;
        leaseMs = leaseMs <= 0 ? 15_000 : leaseMs;
        pollMs = pollMs <= 0 ? 1_000 : pollMs;
        fetchMaxWaitMs = fetchMaxWaitMs <= 0 ? 500 : fetchMaxWaitMs;
        intervalMs = intervalMs <= 0 ? 60_000 : intervalMs;
        bank = bank == null ? "fake" : bank;
    }
}
