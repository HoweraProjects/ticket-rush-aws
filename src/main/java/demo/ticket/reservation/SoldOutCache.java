package demo.ticket.reservation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import demo.ticket.config.DemoProperties;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 規格書第 3.1 節第 ⑦ 步：某票種被判定售完後，本節點在 TTL 內直接回 SOLD_OUT，不寫 DB、不搶庫存列鎖。
 * 只會「提早拒絕」；過期後再查一次 DB，到期釋放的票就能重新賣出。
 */
@Component
public class SoldOutCache {

    private final Duration ttl;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Instant> soldOutUntil = new ConcurrentHashMap<>();

    @Autowired
    public SoldOutCache(DemoProperties properties, Clock clock) {
        this(properties.cache().soldOutTtl(), clock);
    }

    SoldOutCache(Duration ttl, Clock clock) {
        this.ttl = ttl;
        this.clock = clock;
    }

    public void markSoldOut(long ticketTypeId) {
        soldOutUntil.put(ticketTypeId, clock.instant().plus(ttl));
    }

    public boolean isSoldOut(long ticketTypeId) {
        Instant until = soldOutUntil.get(ticketTypeId);
        if (until == null) {
            return false;
        }
        if (clock.instant().isBefore(until)) {
            return true;
        }
        soldOutUntil.remove(ticketTypeId, until);
        return false;
    }

    /** 給 /api/admin/runtime 觀察用：目前仍有效的票種與剩餘毫秒數。 */
    public Map<Long, Long> snapshot() {
        Instant now = clock.instant();
        Map<Long, Long> result = new TreeMap<>();
        soldOutUntil.forEach((id, until) -> {
            if (now.isBefore(until)) {
                result.put(id, Duration.between(now, until).toMillis());
            }
        });
        return result;
    }
}
