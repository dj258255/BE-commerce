package com.beomsu.becommerce.settlement.internal;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/**
 * 정산 대상 항목 — 결제 승인 1건이 곧 정산의 최소 단위다.
 *
 * <p>{@code paymentId} 유니크로 같은 결제가 두 번 적재되는 것을 DB가 차단한다 — 적재 멱등성.
 * 결제 승인 시각(UTC)을 {@code confirmedDate}로 스냅샷해, 일 단위 배치가 이 날짜로 집계한다.
 */
@Entity
@Table(name = "settlement_items",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_settlement_item_payment", columnNames = {"paymentId"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SettlementItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private long paymentId;

    @Column(nullable = false, length = 64)
    private String orderNo;

    /**
     * 정산을 받을 판매자. <b>{@code null} 이면 플랫폼 직판</b>이다.
     *
     * <p>플랫폼이 직접 판 것도 판매자가 없는 것이 아니라 <b>파는 쪽이 플랫폼인 것</b>이다.
     * 그래서 플랫폼도 자기 판매자 행을 갖고, 이 값은 늘 채워진다(V49).
     */
    @Column(name = "seller_id", nullable = false)
    private long sellerId;

    @Column(nullable = false)
    private long amount;

    /**
     * 정산 집계 기준일. 적재({@link #of}) 시엔 승인일을 placeholder로 담지만(PENDING은 집계 대상이 아니라
     * 이 값이 쓰이지 않는다), <b>구매확정(에스크로 릴리스) 시 {@link #confirm}이 릴리스 날짜로 재스탬프</b>한다.
     *
     * <p>재스탬프가 핵심이다 — 배치는 "그 날짜에 CONFIRMED된 항목"을 집계하는데, 에스크로 홀드는 며칠에
     * 걸쳐 있어 승인일과 확정일이 다르다. 승인일로 그대로 두면 확정된 항목이 승인일 배치(이미 지나감)에도,
     * 확정일 배치(그 날짜엔 confirmedDate가 안 맞음)에도 안 잡혀 <b>영구 미정산</b>이 된다. 확정일로
     * 재스탬프해야 확정 다음 날 배치가 정확히 집계한다.
     */
    @Column(nullable = false)
    private LocalDate confirmedDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private SettlementItemStatus status;

    /** 마지막으로 반영한 취소 순번. 순서가 역전돼 도착한 옛 취소를 막는다. */
    @Column(nullable = false)
    private int lastCancelSeq = -1;

    /**
     * 이 항목이 들어간 정산. SETTLED 전에는 null.
     *
     * <p>정산된 뒤 취소가 오면 <b>어느 지급에서 잘못 나갔는지</b>를 알아야 회수 조정을 만들 수 있다.
     */
    @Column
    private Long settlementId;

    /**
     * 정산된 뒤 마지막으로 회수를 반영한 잔액. 정산 뒤 취소가 아직 없으면 null 이다.
     *
     * <p>SETTLED 항목의 {@code amount} 는 그날 실제로 지급 대상이 된 금액이라 고치지 않는다.
     * 그런데 회수액을 매번 {@code amount - 취소 후 잔액} 으로 구하면 두 번째 취소가 첫 번째 회수분을
     * <b>다시</b> 회수한다(#507: 10,000 → 7,000 → 4,000 에서 -3,000, -6,000). 그래서 회수를 반영한
     * 잔액을 따로 기억하고 그 뒤로 줄어든 만큼만 회수한다.
     */
    @Column(name = "clawback_baseline")
    private Long clawbackBaseline;

    /**
     * 플랫폼이 부담한 쿠폰 할인(#510). 고객이 내지 않았지만 판매자가 받아야 할 돈이라 지급 기준액에 더한다.
     * 주문이 알린 절대값을 {@link #lastCouponSeq} 순번으로 가려 반영한다. 0 이면 쿠폰이 없거나 판매자 부담이다.
     */
    @Column(name = "platform_subsidy", nullable = false)
    private long platformSubsidy;

    /** 마지막으로 반영한 주문의 쿠폰 몫 변경 순번. 재배달 · 역순 도착을 가린다. */
    @Column(name = "last_coupon_seq", nullable = false)
    private int lastCouponSeq;

    /** 정산 뒤 마지막으로 회수를 반영한 플랫폼 부담분. {@link #clawbackBaseline} 과 같은 이유로 따로 둔다. */
    @Column(name = "subsidy_clawback_baseline")
    private Long subsidyClawbackBaseline;

    /**
     * 낙관적 락 버전. 배치의 {@link #markSettled}(CONFIRMED→SETTLED)와 취소 반영의 {@link #cancel}·
     * {@link #applySettleableBalance}(→CANCELED/금액 변경)이 같은 항목을 동시에 쓰면 한쪽 변경이
     * 사라진다(lost update). 늦게 커밋하는 쪽이 예외로 실패하게 해 그 유실을 막는다(ADR-073:59).
     */
    @Version
    private long version;

    private SettlementItem(long paymentId, String orderNo, long amount, LocalDate confirmedDate) {
        this.paymentId = paymentId;
        this.orderNo = orderNo;
        this.amount = amount;
        this.confirmedDate = confirmedDate;
        this.status = SettlementItemStatus.PENDING_CONFIRMATION;
    }

    /** @param sellerId 정산을 받을 판매자. 플랫폼 직판이면 플랫폼 판매자 id 다 */
    public static SettlementItem of(long paymentId, String orderNo, long amount,
                                    LocalDate confirmedDate, long sellerId) {
        return of(paymentId, orderNo, amount, confirmedDate, sellerId, 0L, 0);
    }

    /**
     * @param platformSubsidy 적재 시점의 플랫폼 부담분
     * @param couponSeq       그 값을 계산한 주문의 쿠폰 몫 변경 순번
     */
    public static SettlementItem of(long paymentId, String orderNo, long amount, LocalDate confirmedDate,
                                    long sellerId, long platformSubsidy, int couponSeq) {
        if (platformSubsidy < 0) {
            throw new IllegalArgumentException("플랫폼 부담분은 0 이상이어야 합니다: " + platformSubsidy);
        }
        SettlementItem item = new SettlementItem(paymentId, orderNo, amount, confirmedDate);
        item.sellerId = sellerId;
        item.platformSubsidy = platformSubsidy;
        item.lastCouponSeq = couponSeq;
        return item;
    }

    /** 판매자 지급 기준액 = 고객이 남겨 둔 결제액 + 플랫폼 부담분. 수수료도 이 금액에 붙는다. */
    public long payoutBasis() {
        return Math.addExact(amount, platformSubsidy);
    }

    /**
     * 정산 전 항목의 플랫폼 부담분을 주문이 알린 절대값으로 바꾼다. 옛 순번이면 무시한다(멱등 · 역순 방어).
     */
    public void applyPlatformSubsidy(int couponSeq, long platformSubsidy) {
        if (this.status == SettlementItemStatus.SETTLED) {
            throw new IllegalStateException("정산된 항목은 회수로 처리합니다: " + orderNo);
        }
        if (couponSeq <= lastCouponSeq) {
            return;
        }
        this.lastCouponSeq = couponSeq;
        this.platformSubsidy = Math.max(0L, platformSubsidy);
    }

    /**
     * 정산 뒤 플랫폼 부담분이 줄었을 때 새로 줄어든 만큼만 돌려준다. 옛 순번이면 0.
     * 지급에 쓰인 {@link #platformSubsidy} 는 고치지 않는다.
     */
    public long takePostSettleSubsidyDecrease(int couponSeq, long platformSubsidy) {
        if (this.status != SettlementItemStatus.SETTLED) {
            throw new IllegalStateException("정산 전 항목은 부담분을 바로 고칩니다: " + orderNo);
        }
        if (couponSeq <= lastCouponSeq) {
            return 0L;
        }
        long baseline = (subsidyClawbackBaseline != null) ? subsidyClawbackBaseline : this.platformSubsidy;
        long after = Math.max(0L, platformSubsidy);
        this.lastCouponSeq = couponSeq;
        this.subsidyClawbackBaseline = Math.min(baseline, after);
        return Math.max(0L, baseline - after);
    }

    /**
     * 에스크로 릴리스(구매확정) → 정산 가능. PENDING_CONFIRMATION일 때만 CONFIRMED로 전이하고,
     * {@code confirmedDate}를 <b>릴리스 날짜로 재스탬프</b>한다 — 이 날짜 기준으로 배치가 집계한다.
     *
     * <p>멱등: 이미 CONFIRMED/SETTLED/CANCELED면 상태·날짜 모두 그대로 둔다(이벤트 중복 전달·순서
     * 역전 대비). 재스탬프도 최초 전이 시 1회만 일어나 재배달에 안전하다.
     *
     * @param settlementReadyDate 구매확정(릴리스)이 일어난 날짜 — 정산 집계 기준일
     */
    public void confirm(LocalDate settlementReadyDate) {
        if (this.status == SettlementItemStatus.PENDING_CONFIRMATION) {
            this.status = SettlementItemStatus.CONFIRMED;
            this.confirmedDate = settlementReadyDate;
        }
    }

    /**
     * 배치가 이 항목을 특정 날짜 정산에 집계 완료로 표시한다. CONFIRMED일 때만 SETTLED로 전이한다.
     * (배치는 CONFIRMED만 조회하므로 방어적 가드지만, 멱등·상태 불변식을 엔티티에 고정한다.)
     */
    public void markSettled(Long settlementId) {
        if (this.status == SettlementItemStatus.CONFIRMED) {
            this.status = SettlementItemStatus.SETTLED;
            this.settlementId = settlementId;
        }
    }

    /**
     * 구매확정 전 전액취소 → 정산 제외. PENDING_CONFIRMATION/CONFIRMED일 때만 CANCELED로 전이한다.
     *
     * <p>멱등: 이미 SETTLED(집계 완료)면 차감할 수 없어 무시하고, 이미 CANCELED면 무시한다.
     */
    public void cancel() {
        if (this.status == SettlementItemStatus.PENDING_CONFIRMATION
                || this.status == SettlementItemStatus.CONFIRMED) {
            this.status = SettlementItemStatus.CANCELED;
        }
    }

    /**
     * 부분취소 반영 — 정산 대상 금액을 <b>취소 후 잔액(절대값)으로 세팅</b>한다. 상태는 유지한다
     * (부분취소 후에도 잔액은 여전히 정산 대상).
     *
     * <p><b>멱등</b>: 델타를 빼는 게 아니라 절대 잔액으로 세팅하므로, 같은 취소 이벤트가 at-least-once로
     * 여러 번 배달돼도 같은 값이 되어 이중 차감되지 않는다. 순서 역전은 <b>orderNo 파티션 순서가 아니라</b>
     * {@code lastCancelSeq} 가드가 막는다 — 인프로세스 리스너는 전부 {@code @Async} 라 같은 주문의 취소도
     * 선착순이 보장되지 않는다. SETTLED 항목엔 호출하지 않는다(서비스에서 분기).
     */
    /**
     * 취소 후 <b>잔액을 그대로 세팅</b>한다. 델타를 빼면 재배달 때 두 배로 깎인다.
     *
     * <p><b>절대값 세팅은 중복에는 멱등이지만 순서 역전에는 안전하지 않다.</b>
     * 1차 취소 후 잔액 7,000, 2차 후 4,000인데 2차가 먼저 소비되면
     * 늦게 온 1차가 4,000을 다시 7,000으로 <b>되돌린다.</b> 그래서 취소 순번을 함께 본다.
     *
     * <p>순번은 결제 도메인이 이미 부여하고 있던 값이다. 정산이 자기 번호를 새로 매기면
     * 같은 취소인지 판단할 근거가 사라진다.
     */
    /**
     * 정산된 뒤 온 취소에서 <b>이번에 새로 줄어든 금액</b>을 돌려주고, 그만큼을 반영한 것으로 적는다.
     *
     * <p>기준은 마지막으로 회수를 반영한 잔액이다(처음이면 지급 대상이 된 {@code amount}).
     * 순번이 이미 반영한 것 이하면 0 이다 — 같은 취소의 재배달이거나, 더 뒤의 취소가 먼저 와서 이미
     * 더 낮은 잔액까지 회수한 경우다. 뒤의 취소가 먼저 오면 그 잔액까지 한 번에 회수하므로 합계는 같다.
     *
     * @return 회수할 금액(0 이상). 0 이면 회수할 것이 없다
     */
    public long takePostSettleDecrease(int cancelSeq, long settleableBalance) {
        if (this.status != SettlementItemStatus.SETTLED) {
            throw new IllegalStateException("정산된 항목에만 쓴다: " + this.status);
        }
        if (cancelSeq <= lastCancelSeq) {
            return 0L;
        }
        long baseline = (clawbackBaseline != null) ? clawbackBaseline : amount;
        long after = Math.max(0L, settleableBalance);
        this.lastCancelSeq = cancelSeq;
        this.clawbackBaseline = Math.min(baseline, after);
        return Math.max(0L, baseline - after);
    }

    public void applySettleableBalance(int cancelSeq, long settleableBalance) {
        if (cancelSeq <= lastCancelSeq) {
            return;   // 이미 반영했거나, 더 오래된 취소가 늦게 도착했다
        }
        this.lastCancelSeq = cancelSeq;
        this.amount = Math.max(0L, settleableBalance);
    }
}
