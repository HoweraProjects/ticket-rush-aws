package demo.ticket.common;

import java.util.LinkedHashMap;
import java.util.Map;

import demo.ticket.config.DemoProperties;

import org.springframework.stereotype.Component;

/** 本節點兩類請求的耗時：搶票（POST /api/reservations）與活動讀取（GET /api/events…）。 */
@Component
public class LatencyStats {

    public enum Kind {
        RESERVATION, READ
    }

    private final Map<Kind, LatencyWindow> windows = new LinkedHashMap<>();

    public LatencyStats(DemoProperties properties) {
        for (Kind kind : Kind.values()) {
            windows.put(kind, new LatencyWindow(properties.latency().window(), properties.latency().maxSamples(),
                    System::nanoTime));
        }
    }

    public void record(Kind kind, long durationNanos) {
        windows.get(kind).record(durationNanos);
    }

    public Map<String, LatencyWindow.Summary> snapshot() {
        Map<String, LatencyWindow.Summary> result = new LinkedHashMap<>();
        windows.forEach((kind, window) -> result.put(kind.name().toLowerCase(), window.summary()));
        return result;
    }
}
