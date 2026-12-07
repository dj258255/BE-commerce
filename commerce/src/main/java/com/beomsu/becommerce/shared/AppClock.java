package com.beomsu.becommerce.shared;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

/**
 * 결제 사가 경로가 읽는 시계.
 *
 * <p>엔티티(Payment, Order, WebhookEvent …)가 상태 전이 시각을 스스로 찍기 때문에 스프링 빈 주입이 닿지
 * 않는다. 그래서 정적 시계 하나로 모았다. 운영에서는 {@link Clock#systemDefaultZone()} 그대로라
 * {@code Instant.now()}·{@code LocalDateTime.now()}와 결과가 같다.
 *
 * <p>결정적 시뮬레이션 테스트(#543)가 이 시계를 시드로 움직이는 시계로 바꾼다. 복구 배치의 나이 조건
 * (결과 모름 1분, 멈춘 체크아웃 10분, 웹훅 재시도 5초)이 벽시계를 읽으면 시뮬레이터가 시간을 건너뛸 수
 * 없어 같은 시드가 같은 결과를 내지 못한다.
 *
 * <p>바꾸는 쪽은 테스트뿐이다. 운영 코드는 {@link #now()}·{@link #clock()}만 읽는다.
 */
public final class AppClock {

    private static volatile Clock clock = Clock.systemDefaultZone();

    private AppClock() {
    }

    public static Clock clock() {
        return clock;
    }

    public static Instant now() {
        return clock.instant();
    }

    /**
     * 생성 시점에 붙잡지 않고 읽을 때마다 현재 시계를 따르는 {@link Clock}. 빈 생성자에서 {@code Clock}을
     * 받아 두는 클래스(불변식 검사 등)가 테스트의 시계 교체를 놓치지 않게 한다.
     */
    public static Clock live() {
        return LIVE;
    }

    /** 테스트 전용. 끝나면 {@link #reset()}으로 되돌린다. */
    public static void useForTesting(Clock testClock) {
        clock = Objects.requireNonNull(testClock);
    }

    public static void reset() {
        clock = Clock.systemDefaultZone();
    }

    private static final Clock LIVE = new Clock() {
        @Override
        public ZoneId getZone() {
            return clock.getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return clock.withZone(zone);
        }

        @Override
        public Instant instant() {
            return clock.instant();
        }
    };
}
