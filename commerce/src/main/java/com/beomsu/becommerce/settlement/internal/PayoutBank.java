package com.beomsu.becommerce.settlement.internal;

import java.util.Optional;

/**
 * 은행 지급 지시 포트(#559, ADR-094). 실제 은행 연동은 아직 없고 {@link FakePayoutBank} 만 있다.
 *
 * <p>이 포트가 은행에 요구하는 것은 둘이다(ADR-092 L7).
 * <ul>
 *   <li>같은 reference 에 대해 이미 본 것보다 작은 fencing token 의 지시를 거절한다</li>
 *   <li>우리 reference 로 지시가 들어왔는지 조회할 수 있다</li>
 * </ul>
 * reference 를 영구 멱등 키로 쓰는 은행이면 둘 다 필요 없다. 그런 은행을 가정하지 않는 것이 ADR-092 의 전제다.
 */
interface PayoutBank {

    /** 우리 reference 로 들어온 지시가 있으면 돌려준다. */
    Optional<BankPayout> lookup(String instructionReference);

    /**
     * 지급 지시를 보낸다.
     *
     * @throws StaleFencingTokenException 같은 reference 에 더 큰 token 이 이미 왔다(늦게 깨어난 앞 주인)
     * @throws PayoutResultUnknownException 은행이 받았는지 모른다(응답 유실 · 시간 초과)
     */
    BankPayout send(PayoutInstruction instruction);

    record PayoutInstruction(String instructionReference, long sellerId, String currency, long amount,
                             long fencingToken) {
    }

    record BankPayout(String instructionReference, String bankReference, String currency, long amount) {
    }

    final class StaleFencingTokenException extends RuntimeException {
        StaleFencingTokenException(String reference, long token, long highest) {
            super("작은 fencing token 거절 reference=" + reference + " token=" + token + " 본 것=" + highest);
        }
    }

    final class PayoutResultUnknownException extends RuntimeException {
        PayoutResultUnknownException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
