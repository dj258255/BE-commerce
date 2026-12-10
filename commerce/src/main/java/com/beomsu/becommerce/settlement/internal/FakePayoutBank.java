package com.beomsu.becommerce.settlement.internal;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 메모리 안 가짜 은행(#559). 인스턴스 하나 안에서만 의미가 있다. 개발 · 테스트용이다.
 *
 * <p>진짜 은행처럼 <b>reference 를 영구 멱등 키로 쓰지 않는다.</b> 같은 reference 로 두 번 지시가 오면 두 번
 * 지급하고 {@link #duplicatePayouts()} 에 센다. 그래야 이중 지급이 테스트에서 보인다.
 *
 * <p>{@link #loseResponseFor} 로 고른 reference 는 지시를 받아 지급한 뒤 응답만 잃는다(결과 모름).
 */
class FakePayoutBank implements PayoutBank {

    private final long latencyMs;
    private final Map<String, BankPayout> accepted = new ConcurrentHashMap<>();
    private final Map<String, Long> highestToken = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sends = new ConcurrentHashMap<>();
    private final Set<String> loseResponse = ConcurrentHashMap.newKeySet();
    private final AtomicInteger duplicates = new AtomicInteger();
    private final AtomicInteger staleRejected = new AtomicInteger();
    private final AtomicInteger lookups = new AtomicInteger();

    FakePayoutBank(long latencyMs) {
        this.latencyMs = latencyMs;
    }

    @Override
    public Optional<BankPayout> lookup(String instructionReference) {
        lookups.incrementAndGet();
        pause();
        return Optional.ofNullable(accepted.get(instructionReference));
    }

    @Override
    public BankPayout send(PayoutInstruction instruction) {
        pause();
        String ref = instruction.instructionReference();
        BankPayout payout;
        synchronized (lockFor(ref)) {
            long highest = highestToken.getOrDefault(ref, 0L);
            if (instruction.fencingToken() < highest) {
                staleRejected.incrementAndGet();
                throw new StaleFencingTokenException(ref, instruction.fencingToken(), highest);
            }
            highestToken.put(ref, instruction.fencingToken());
            if (sends.computeIfAbsent(ref, k -> new AtomicInteger()).incrementAndGet() > 1) {
                duplicates.incrementAndGet();
            }
            payout = new BankPayout(ref, "FAKE-" + UUID.randomUUID(), instruction.currency(), instruction.amount());
            accepted.put(ref, payout);
        }
        if (loseResponse.remove(ref)) {
            throw new PayoutResultUnknownException("응답 유실(주입) reference=" + ref, null);
        }
        return payout;
    }

    private Object lockFor(String ref) {
        return sends.computeIfAbsent(ref, k -> new AtomicInteger());
    }

    private void pause() {
        if (latencyMs <= 0) {
            return;
        }
        try {
            Thread.sleep(latencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PayoutResultUnknownException("은행 호출 중 인터럽트", e);
        }
    }

    /** 다음 지시 한 번은 받아서 지급한 뒤 응답만 잃는다. */
    void loseResponseFor(String instructionReference) {
        loseResponse.add(instructionReference);
    }

    int payoutsFor(String instructionReference) {
        AtomicInteger n = sends.get(instructionReference);
        return n == null ? 0 : n.get();
    }

    int acceptedCount() {
        return accepted.size();
    }

    int duplicatePayouts() {
        return duplicates.get();
    }

    int staleRejected() {
        return staleRejected.get();
    }

    int lookups() {
        return lookups.get();
    }
}
