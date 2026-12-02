package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.order.internal.OrderException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 쿠폰 · 줄 취소 오류의 HTTP 상태(#537). 매핑에 없는 코드는 400으로 떨어져 컴파일도 테스트도 통과하므로 여기서 고정한다.
 * 409는 "주문을 다시 조회하고 판단", 400은 "요청을 고쳐라"로 클라이언트가 다르게 움직인다.
 */
class LineCancelErrorStatusTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @ParameterizedTest
    @CsvSource({
            "CANCEL_IN_PROGRESS, 409",
            "CANCEL_STATE_MISMATCH, 409",
            "LINE_ALREADY_CANCELED, 409",
            "COUPON_REFUND_NEGATIVE, 409",
            "COUPON_NOT_FOUND, 404",
            "LINE_CANCEL_ONLY, 400",
            "SELLER_MIXED, 400",
            "COUPON_MIN_ORDER_NOT_MET, 400",
            "COUPON_EXCEEDS_ORDER, 400"
    })
    void statusOf(String code, int status) {
        assertThat(handler.handleDomain(new OrderException(code, "x")).getStatusCode().value()).isEqualTo(status);
    }
}
