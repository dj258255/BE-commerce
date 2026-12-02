package com.beomsu.becommerce.order.internal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 발급할 수 있는 쿠폰의 현재 조건. 주문은 이 값을 {@link CouponTerms} 로 복사해 가고, 그 뒤로는 이 행을 읽지 않는다.
 *
 * <p>발급 수량, 1인 1회 같은 사용 제한과 취소 뒤 재발급은 아직 없다(ADR-089 범위 밖).
 */
@Entity
@Table(name = "coupons")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Coupon {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 40, unique = true)
    private String code;

    @Column(nullable = false)
    private long discountAmount;

    @Column(nullable = false)
    private long minOrderAmount;

    @Column(nullable = false)
    private int platformShareBps;

    @Column(nullable = false)
    private boolean active;

    @Column(nullable = false)
    private Instant createdAt;

    public static Coupon of(String code, long discountAmount, long minOrderAmount, int platformShareBps) {
        CouponTerms validated = new CouponTerms(code, discountAmount, minOrderAmount, platformShareBps);
        Coupon c = new Coupon();
        c.code = validated.code();
        c.discountAmount = validated.discountAmount();
        c.minOrderAmount = validated.minOrderAmount();
        c.platformShareBps = validated.platformShareBps();
        c.active = true;
        c.createdAt = Instant.now();
        return c;
    }

    /** 주문에 붙일 조건 스냅샷. */
    public CouponTerms terms() {
        return new CouponTerms(code, discountAmount, minOrderAmount, platformShareBps);
    }
}
