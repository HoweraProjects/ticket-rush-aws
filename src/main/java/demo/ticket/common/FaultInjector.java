package demo.ticket.common;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import demo.ticket.config.DemoProperties;

import org.springframework.stereotype.Component;

/**
 * 規格書第 12.2 節：只在 demo.fault-injection.enabled=true 時生效。
 * 測試以程式「布置」某個注入點，下一次經過時丟出例外，之後自動解除。沒有任何對外 API 可以開啟。
 */
@Component
public class FaultInjector {

    public enum Point {
        RESERVATION_AFTER_INVENTORY_UPDATE,
        RESERVATION_AFTER_ORDER_INSERT,
        RESERVATION_AFTER_COMMIT,
        WEBHOOK_AFTER_EVENT_INSERT,
        EXPIRY_AFTER_ORDER_UPDATE
    }

    private final boolean enabled;
    private final Set<Point> armed = ConcurrentHashMap.newKeySet();

    public FaultInjector(DemoProperties properties) {
        this.enabled = properties.faultInjection().enabled();
    }

    public void armOnce(Point point) {
        if (!enabled) {
            throw new IllegalStateException("Fault injection is disabled");
        }
        armed.add(point);
    }

    public void hit(Point point) {
        if (enabled && armed.remove(point)) {
            throw new InjectedFaultException(point);
        }
    }

    public void clear() {
        armed.clear();
    }
}
