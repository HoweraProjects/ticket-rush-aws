package demo.ticket.reservation;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.stereotype.Component;

/** 本節點的搶票結果計數（規格書第 10 節 reservation.result 的維度）；之後接到 CloudWatch。 */
@Component
public class ReservationStats {

    public enum Outcome {
        HELD,
        REPLAY,
        SOLD_OUT_DB,
        SOLD_OUT_CACHE,
        NOT_ON_SALE,
        KEY_CONFLICT,
        BUSY_ADMISSION,
        BUSY_USER_IN_FLIGHT,
        BUSY_DB,
        ERROR
    }

    private final Map<Outcome, LongAdder> counters = new EnumMap<>(Outcome.class);

    public ReservationStats() {
        for (Outcome outcome : Outcome.values()) {
            counters.put(outcome, new LongAdder());
        }
    }

    public void record(Outcome outcome) {
        counters.get(outcome).increment();
    }

    public long count(Outcome outcome) {
        return counters.get(outcome).sum();
    }

    public Map<Outcome, Long> snapshot() {
        Map<Outcome, Long> result = new EnumMap<>(Outcome.class);
        counters.forEach((outcome, adder) -> result.put(outcome, adder.sum()));
        return result;
    }
}
