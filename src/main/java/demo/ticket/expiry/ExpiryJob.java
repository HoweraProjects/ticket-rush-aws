package demo.ticket.expiry;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import demo.ticket.common.DbTx;
import demo.ticket.common.FaultInjector;
import demo.ticket.common.FaultInjector.Point;
import demo.ticket.config.DemoProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 規格書第 5.4 節：每個節點定期把到期的 HELD 訂單改為 EXPIRED，並在同一交易回補庫存。
 * FOR NO KEY UPDATE SKIP LOCKED 讓多節點同時執行也不會重複處理（與付款交易互斥，但不和外鍵的 KEY SHARE 鎖衝突）；
 * inventory 的 CHECK 擋住任何重複回補。
 * 關閉時最先停止（phase 最大），停止取新批次，進行中的交易完成後才退出。
 */
@Component
public class ExpiryJob implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ExpiryJob.class);

    private final JdbcClient jdbc;
    private final DbTx tx;
    private final FaultInjector faults;
    private final boolean enabled;
    private final Duration interval;
    private final int batchSize;

    private final AtomicLong released = new AtomicLong();
    private final AtomicLong failedRuns = new AtomicLong();
    private final AtomicReference<Instant> lastRunAt = new AtomicReference<>();
    private final AtomicReference<String> lastError = new AtomicReference<>();

    private volatile ScheduledExecutorService scheduler;

    public ExpiryJob(JdbcClient jdbc, DbTx tx, FaultInjector faults, DemoProperties properties) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.faults = faults;
        this.enabled = properties.expiry().enabled();
        this.interval = properties.expiry().interval();
        this.batchSize = properties.expiry().batchSize();
    }

    /** 處理所有已到期的保留；某一批滿了就立即再跑下一批。回傳本次釋放的筆數。 */
    public int runOnce() {
        int total = 0;
        while (true) {
            int count = expireOneBatch();
            total += count;
            if (count < batchSize) {
                break;
            }
        }
        released.addAndGet(total);
        lastRunAt.set(Instant.now());
        return total;
    }

    private int expireOneBatch() {
        return tx.execute(status -> {
            List<Long> ticketTypeIds = jdbc.sql("""
                            WITH due AS (
                                SELECT id
                                FROM ticket_order
                                WHERE status = 'HELD' AND expires_at <= clock_timestamp()
                                ORDER BY expires_at
                                LIMIT :batch
                                FOR NO KEY UPDATE SKIP LOCKED
                            )
                            UPDATE ticket_order o
                            SET status = 'EXPIRED', expired_at = clock_timestamp()
                            FROM due
                            WHERE o.id = due.id
                            RETURNING o.ticket_type_id
                            """)
                    .param("batch", batchSize)
                    .query(Long.class)
                    .list();
            if (ticketTypeIds.isEmpty()) {
                return 0;
            }
            faults.hit(Point.EXPIRY_AFTER_ORDER_UPDATE);

            // 依 ticket_type_id 由小到大回補，多個工作同時執行也不會互相死鎖
            Map<Long, Integer> counts = new TreeMap<>();
            ticketTypeIds.forEach(id -> counts.merge(id, 1, Integer::sum));
            counts.forEach((ticketTypeId, count) -> jdbc.sql("""
                            UPDATE inventory
                            SET available = available + :count, updated_at = now()
                            WHERE ticket_type_id = :ticketTypeId
                            """)
                    .param("count", count)
                    .param("ticketTypeId", ticketTypeId)
                    .update());
            return ticketTypeIds.size();
        });
    }

    private void runScheduled() {
        try {
            int count = runOnce();
            if (count > 0) {
                log.info("Expired {} held orders", count);
            }
            lastError.set(null);
        } catch (RuntimeException e) {
            // 失敗的批次已整筆回滾，下一輪再處理
            failedRuns.incrementAndGet();
            lastError.set(e.toString());
            log.warn("Expiry run failed: {}", e.toString());
        }
    }

    @Override
    public void start() {
        if (!enabled || scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "expiry-job");
            thread.setDaemon(true);
            return thread;
        });
        long millis = interval.toMillis();
        scheduler.scheduleWithFixedDelay(this::runScheduled, millis, millis, TimeUnit.MILLISECONDS);
        log.info("Expiry job started (interval {}, batch size {})", interval, batchSize);
    }

    @Override
    public void stop() {
        ScheduledExecutorService current = scheduler;
        if (current == null) {
            return;
        }
        current.shutdown();
        try {
            if (!current.awaitTermination(10, TimeUnit.SECONDS)) {
                current.shutdownNow();
            }
        } catch (InterruptedException e) {
            current.shutdownNow();
            Thread.currentThread().interrupt();
        }
        scheduler = null;
    }

    @Override
    public boolean isRunning() {
        return scheduler != null;
    }

    public boolean enabled() {
        return enabled;
    }

    public long releasedCount() {
        return released.get();
    }

    public long failedRuns() {
        return failedRuns.get();
    }

    public Instant lastRunAt() {
        return lastRunAt.get();
    }

    public String lastError() {
        return lastError.get();
    }
}
