package com.beomsu.becommerce.settlement.internal;

import org.springframework.modulith.events.Externalized;

/**
 * 지급일이 된 정산의 지급 지시를 요청한다(#559). 지급 지시 표에 행을 넣는 트랜잭션에서 발행하므로
 * Modulith 발행 레지스트리(Outbox)가 Kafka 까지 at-least-once 로 나른다.
 *
 * <p>kafka 프로파일이 아니면 외부화가 꺼져 있어 아무 데도 안 나간다. 이 이벤트를 내는 스케줄러도
 * {@code app.settlement.payout.dispatch.mode=share-group} 일 때만 뜬다.
 *
 * <p>key 를 정산 id 로 잡지만 share group 은 key 순서를 지키지 않는다. 순서가 필요 없는 일이라 고른 방식이다.
 */
@Externalized(PayoutDispatchRequested.TOPIC + "::#{settlementId}")
record PayoutDispatchRequested(long settlementId, String instructionReference) {

    static final String TOPIC = "settlement.payout-dispatch";
}
