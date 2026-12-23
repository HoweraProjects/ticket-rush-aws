package demo.ticket.common;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 展示控制台延遲統計的單元測試：百分位數、時間視窗、容量上限。 */
class LatencyWindowTest {

    private static final long MS = 1_000_000;

    private final AtomicLong now = new AtomicLong();

    @Test
    void percentilesUseNearestRank() {
        LatencyWindow window = new LatencyWindow(Duration.ofSeconds(10), 1000, now::get);
        for (int ms = 1; ms <= 100; ms++) {
            window.record(ms * MS);
        }

        LatencyWindow.Summary summary = window.summary();

        assertThat(summary.count()).isEqualTo(100);
        assertThat(summary.p50()).isEqualTo(50.0);
        assertThat(summary.p95()).isEqualTo(95.0);
        assertThat(summary.p99()).isEqualTo(99.0);
        assertThat(summary.max()).isEqualTo(100.0);
        assertThat(summary.windowSeconds()).isEqualTo(10);
    }

    @Test
    void samplesOlderThanTheWindowAreIgnored() {
        LatencyWindow window = new LatencyWindow(Duration.ofSeconds(10), 1000, now::get);
        window.record(900 * MS);
        now.addAndGet(Duration.ofSeconds(11).toNanos());
        window.record(3 * MS);

        LatencyWindow.Summary summary = window.summary();

        assertThat(summary.count()).isEqualTo(1);
        assertThat(summary.max()).isEqualTo(3.0);
    }

    @Test
    void onlyTheNewestSamplesAreKeptWhenFull() {
        LatencyWindow window = new LatencyWindow(Duration.ofSeconds(10), 3, now::get);
        for (long ms : new long[] {500, 1, 2, 3}) {
            window.record(ms * MS);
        }

        LatencyWindow.Summary summary = window.summary();

        assertThat(summary.count()).isEqualTo(3);
        assertThat(summary.max()).isEqualTo(3.0);
    }

    @Test
    void emptyWindowReportsZeros() {
        LatencyWindow.Summary summary = new LatencyWindow(Duration.ofSeconds(10), 10, now::get).summary();

        assertThat(summary.count()).isZero();
        assertThat(summary.p95()).isZero();
        assertThat(summary.max()).isZero();
    }
}
