package demo.ticket.reservation;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import demo.ticket.config.DemoProperties;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 規格書第 3.1 節第 ④ 步：每節點同時進資料庫的搶票請求數上限。
 * 拿不到許可就讓請求快速得到 429，而不是在連線池排隊到逾時。
 */
@Component
public class AdmissionGate {

    private final int permits;
    private final Duration acquireTimeout;
    private final Semaphore semaphore;

    @Autowired
    public AdmissionGate(DemoProperties properties) {
        this(properties.admission().permits(), properties.admission().acquireTimeout());
    }

    AdmissionGate(int permits, Duration acquireTimeout) {
        this.permits = permits;
        this.acquireTimeout = acquireTimeout;
        this.semaphore = new Semaphore(permits);
    }

    /** 取得許可成功回傳 true；呼叫端必須在 finally 呼叫 release()。 */
    public boolean tryAcquire() {
        try {
            return semaphore.tryAcquire(acquireTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void release() {
        semaphore.release();
    }

    public int permits() {
        return permits;
    }

    public int inUse() {
        return permits - semaphore.availablePermits();
    }

    public int waiting() {
        return semaphore.getQueueLength();
    }
}
