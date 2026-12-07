package com.beomsu.becommerce.dst;

import org.springframework.core.task.AsyncTaskExecutor;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 커밋 뒤 비동기 리스너({@code @ApplicationModuleListener})를 시뮬레이터의 행위자로 바꾼다(#543).
 *
 * <p>시뮬레이터 행위자 안에서 제출된 작업은 바로 돌지 않고 스케줄러 큐에 들어가 시드가 고른 순서로 돈다.
 * 그 밖(컨텍스트 기동, 시드 준비 단계)에서 제출된 작업은 그 자리에서 돈다.
 */
final class SimTaskExecutor implements AsyncTaskExecutor {

    private volatile SimScheduler sim;
    private final AtomicInteger seq = new AtomicInteger();
    private final AtomicInteger submittedToSim = new AtomicInteger();

    void attach(SimScheduler sim) {
        this.sim = sim;
        this.seq.set(0);
    }

    int submittedToSim() {
        return submittedToSim.get();
    }

    @Override
    public void execute(Runnable task) {
        SimScheduler s = sim;
        if (s != null && s.onSimThread()) {
            submittedToSim.incrementAndGet();
            s.spawn("async-" + seq.incrementAndGet(), task);
        } else {
            task.run();
        }
    }
}
