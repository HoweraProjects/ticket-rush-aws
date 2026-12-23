package demo.ticket.common;

import java.time.Duration;
import java.util.Arrays;
import java.util.function.LongSupplier;

/**
 * 最近一段時間的請求耗時，用來算 P50／P95／P99。只存在本節點記憶體，固定大小的環狀陣列，
 * 超過容量時覆蓋最舊的樣本。展示用的統計，不追求跨節點合併。
 */
public final class LatencyWindow {

    public record Summary(long windowSeconds, int count, double p50, double p95, double p99, double max) {
    }

    private final long windowNanos;
    private final LongSupplier nanoClock;
    private final long[] recordedAt;
    private final long[] durations;
    private long written;

    public LatencyWindow(Duration window, int capacity, LongSupplier nanoClock) {
        this.windowNanos = window.toNanos();
        this.nanoClock = nanoClock;
        this.recordedAt = new long[capacity];
        this.durations = new long[capacity];
    }

    public synchronized void record(long durationNanos) {
        int slot = (int) (written % durations.length);
        recordedAt[slot] = nanoClock.getAsLong();
        durations[slot] = durationNanos;
        written++;
    }

    /** 視窗內樣本的百分位數（nearest-rank），單位毫秒，取到小數一位。 */
    public Summary summary() {
        long[] recent;
        synchronized (this) {
            long now = nanoClock.getAsLong();
            int filled = (int) Math.min(written, durations.length);
            recent = new long[filled];
            int n = 0;
            for (int i = 0; i < filled; i++) {
                if (now - recordedAt[i] <= windowNanos) {
                    recent[n++] = durations[i];
                }
            }
            recent = Arrays.copyOf(recent, n);
        }
        Arrays.sort(recent);
        return new Summary(Duration.ofNanos(windowNanos).toSeconds(), recent.length,
                percentile(recent, 50), percentile(recent, 95), percentile(recent, 99),
                recent.length == 0 ? 0 : millis(recent[recent.length - 1]));
    }

    private static double percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return millis(sorted[Math.max(0, rank - 1)]);
    }

    private static double millis(long nanos) {
        return Math.round(nanos / 100_000.0) / 10.0;
    }
}
