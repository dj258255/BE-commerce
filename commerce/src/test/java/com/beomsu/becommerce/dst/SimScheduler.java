package com.beomsu.becommerce.dst;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * 시드로 구동되는 협력 스케줄러(#543).
 *
 * <p>행위자(고객의 결제 요청, 복구 배치 틱, 커밋 뒤 비동기 리스너, 웹훅 도착)는 각자 진짜 스레드에서 운영 코드
 * 경로를 그대로 탄다. 다만 <b>한 번에 하나만</b> 돈다. 행위자는 {@link #yieldPoint}에서만 제어를 돌려주고,
 * 다음에 누가 돌지는 시드로 만든 {@link Random}이 정한다. 그래서 같은 시드는 같은 순서를 만든다.
 *
 * <p>양보 지점은 PG 승인 호출 하나다. 사가에서 트랜잭션 밖에 있는 유일한 외부 호출이라 DB 락을 쥔 채 멈추는
 * 일이 없고, 실제 경합 창(승인 응답이 오기 전에 복구 · 재시도 · 웹훅이 끼어드는 순간)이 바로 거기다.
 *
 * <p>시간은 {@link SimClock}이 쥔다. 행위자가 하나도 없거나 시드가 고르면 다음 타이머 시각으로 건너뛴다.
 */
final class SimScheduler {

    /** 양보 지점에서 다시 깨어날 때 던져 프로세스가 그 자리에서 죽은 것처럼 만든다. */
    static final class Crash extends Error {
        Crash() {
            super("sim crash", null, false, false);
        }
    }

    final class Actor {
        final String name;
        final Semaphore baton = new Semaphore(0);
        Thread thread;
        volatile boolean crashOnResume;

        Actor(String name) {
            this.name = name;
        }
    }

    private record Timer(Instant at, long seq, String name, Runnable body) {
    }

    private final Random rnd;
    private final SimClock clock;
    private final Instant origin;
    private final List<String> events = new ArrayList<>();
    private final List<Actor> ready = new ArrayList<>();
    private final PriorityQueue<Timer> timers =
            new PriorityQueue<>(Comparator.comparing(Timer::at).thenComparingLong(Timer::seq));
    private final Semaphore schedulerBaton = new Semaphore(0);
    private final ThreadLocal<Actor> self = new ThreadLocal<>();
    private final List<Throwable> unexpected = new ArrayList<>();
    private UnaryOperator<String> redactor = UnaryOperator.identity();
    private long timerSeq;
    private int crashPercent;

    SimScheduler(long seed, SimClock clock) {
        this.rnd = new Random(seed);
        this.clock = clock;
        this.origin = clock.instant();
    }

    Random random() {
        return rnd;
    }

    SimClock clock() {
        return clock;
    }

    /** 양보 지점에서 깨어날 때 프로세스가 죽을 확률(%). */
    void crashPercent(int percent) {
        this.crashPercent = percent;
    }

    /** 사건 로그에서 실행마다 바뀌는 값(ULID 주문번호 등)을 별칭으로 바꾼다. */
    void redactor(UnaryOperator<String> redactor) {
        this.redactor = redactor;
    }

    boolean onSimThread() {
        return self.get() != null;
    }

    void log(String message) {
        long ms = Duration.between(origin, clock.instant()).toMillis();
        events.add(String.format("%7.1fs %s", ms / 1000.0, redactor.apply(message)));
    }

    List<String> events() {
        return events;
    }

    List<Throwable> unexpected() {
        return unexpected;
    }

    /** 바로 실행 가능한 행위자를 만든다. 행위자 안에서 불러도 된다(커밋 뒤 리스너). */
    void spawn(String name, Runnable body) {
        Actor actor = new Actor(name);
        actor.thread = new Thread(() -> {
            self.set(actor);
            actor.baton.acquireUninterruptibly();
            try {
                body.run();
            } catch (Crash crash) {
                log("crash " + name);
            } catch (ExpectedOutcome outcome) {
                log(name + " -> " + outcome.getMessage());
            } catch (Throwable t) {
                log(name + " !! " + t.getClass().getSimpleName() + ": " + firstLine(t.getMessage()));
                synchronized (unexpected) {
                    unexpected.add(t);
                }
            } finally {
                schedulerBaton.release();
            }
        }, "sim-" + name);
        actor.thread.setDaemon(true);
        actor.thread.start();
        ready.add(actor);
    }

    /** 지금부터 {@code after} 뒤에 행위자를 만든다. */
    void schedule(Duration after, String name, Runnable body) {
        timers.add(new Timer(clock.instant().plus(after), timerSeq++, name, body));
    }

    /**
     * 행위자 안에서 부른다. 제어를 스케줄러에 돌려주고 다시 고를 때까지 기다린다. 시뮬레이터 밖(컨텍스트
     * 기동 등)에서 불리면 아무것도 하지 않는다.
     */
    void yieldPoint(String what) {
        Actor actor = self.get();
        if (actor == null) {
            return;
        }
        if (crashPercent > 0 && rnd.nextInt(100) < crashPercent) {
            actor.crashOnResume = true;
        }
        ready.add(actor);
        schedulerBaton.release();
        actor.baton.acquireUninterruptibly();
        if (actor.crashOnResume) {
            throw new Crash();
        }
    }

    /**
     * {@code horizon}까지 행위자와 타이머를 돌리고, 그 뒤에 남은 행위자를 모두 비운다. 타이머는 행위자가 있어도
     * 시드가 고르면 먼저 터진다(응답이 늦게 오는 동안 배치가 끼어드는 경우).
     */
    void run(Duration horizon) {
        Instant end = clock.instant().plus(horizon);
        while (true) {
            boolean timerDue = !timers.isEmpty() && !timers.peek().at().isAfter(end);
            if (!ready.isEmpty() && (!timerDue || rnd.nextInt(4) != 0)) {
                step(ready.remove(rnd.nextInt(ready.size())));
            } else if (timerDue) {
                Timer t = timers.poll();
                if (t.at().isAfter(clock.instant())) {
                    clock.set(t.at());
                }
                spawn(t.name(), t.body());
            } else {
                break;
            }
        }
    }

    /**
     * 정리 단계 전에 우리 쪽 타이머(고객 요청, 배치 틱)만 버린다. 바깥 세계의 사건(PG의 늦은 승인, 웹훅)은 남긴다.
     * 처음에는 전부 버렸는데, 그러면 늦은 승인이 영원히 오지 않아 PG가 "처리 중"에 멈춘 세계가 되고 결과 모름이
     * 정지 상태에 남는다. 실제 PG에는 없는 상황이라 시뮬레이터 쪽 결함이었다(seed 28).
     */
    void dropOwnTimers(java.util.function.Predicate<String> external) {
        timers.removeIf(t -> !external.test(t.name()));
    }

    private void step(Actor actor) {
        // 코드가 도는 동안에도 시간은 흐른다. 시계를 멈춰 두면 실제로는 거의 없는 "같은 시각" 두 행이 흔해진다
        // (seed 1340: 두 결제 시도의 요청 시각이 같아 복구가 엉뚱한 시도를 집음). 결정성을 깨지 않게 고정 폭만 흘린다
        clock.advance(Duration.ofMillis(1));
        actor.baton.release();
        try {
            if (!schedulerBaton.tryAcquire(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("행위자 " + actor.name
                        + " 가 60초 동안 양보하지 않았다(다른 행위자가 쥔 DB 락을 기다리는지 볼 것)\n"
                        + String.join("\n", events));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int nl = s.indexOf('\n');
        String line = nl < 0 ? s : s.substring(0, nl);
        return line.length() > 160 ? line.substring(0, 160) : line;
    }

    /** 운영 코드가 던지는 정상 결과(이미 결제됨, 결과 대기 등). 로그에만 남기고 예상 밖 오류로 세지 않는다. */
    static final class ExpectedOutcome extends RuntimeException {
        ExpectedOutcome(String message) {
            super(message, null, false, false);
        }
    }

    /** 시드 하나가 쥐는 시계. 행위자가 돌지 않을 때만 움직인다. */
    static final class SimClock extends Clock {
        private volatile Instant now;
        private final ZoneId zone;

        SimClock(Instant start) {
            this(start, ZoneId.systemDefault());
        }

        private SimClock(Instant start, ZoneId zone) {
            this.now = start;
            this.zone = zone;
        }

        void set(Instant instant) {
            this.now = instant;
        }

        void advance(Duration d) {
            this.now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            SimClock outer = this;
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return zone;
                }

                @Override
                public Clock withZone(ZoneId z) {
                    return outer.withZone(z);
                }

                @Override
                public Instant instant() {
                    return outer.instant();
                }
            };
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
