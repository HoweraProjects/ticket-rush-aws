package demo.ticket.reservation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 三道流量閘門的單元測試（不需要資料庫）。 */
class TrafficGateUnitTest {

    @Test
    void admissionGateRejectsWhenAllPermitsAreTaken() {
        AdmissionGate gate = new AdmissionGate(2, Duration.ofMillis(20));

        assertThat(gate.tryAcquire()).isTrue();
        assertThat(gate.tryAcquire()).isTrue();
        assertThat(gate.inUse()).isEqualTo(2);

        long start = System.nanoTime();
        assertThat(gate.tryAcquire()).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(15));

        gate.release();
        assertThat(gate.tryAcquire()).isTrue();
    }

    @Test
    void userInFlightGuardAllowsOneRequestPerUser() {
        UserInFlightGuard guard = new UserInFlightGuard(1);

        assertThat(guard.tryEnter(7)).isTrue();
        assertThat(guard.tryEnter(7)).isFalse();
        assertThat(guard.tryEnter(8)).isTrue();

        guard.release(7);
        assertThat(guard.tryEnter(7)).isTrue();
        guard.release(7);
        guard.release(8);
        assertThat(guard.usersInFlight()).isZero();
    }

    @Test
    void soldOutCacheExpiresSoReleasedTicketsCanSellAgain() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-21T00:00:00Z"));
        SoldOutCache cache = new SoldOutCache(Duration.ofSeconds(2), clock);

        assertThat(cache.isSoldOut(1)).isFalse();
        cache.markSoldOut(1);
        assertThat(cache.isSoldOut(1)).isTrue();
        assertThat(cache.isSoldOut(2)).isFalse();

        clock.advance(Duration.ofMillis(1_999));
        assertThat(cache.isSoldOut(1)).isTrue();
        clock.advance(Duration.ofMillis(1));
        assertThat(cache.isSoldOut(1)).isFalse();
        assertThat(cache.snapshot()).isEmpty();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration duration) {
            now.updateAndGet(i -> i.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
