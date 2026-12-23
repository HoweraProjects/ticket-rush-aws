package demo.ticket.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import demo.ticket.common.LatencyStats;
import demo.ticket.config.NodeInfo;
import demo.ticket.expiry.ExpiryJob;
import demo.ticket.reservation.AdmissionGate;
import demo.ticket.reservation.ReservationStats;
import demo.ticket.reservation.SoldOutCache;
import demo.ticket.reservation.UserInFlightGuard;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節 GET /api/admin/runtime：本節點的流量閘門與連線池狀態，壓測與展示時觀察用。 */
@RestController
public class RuntimeController {

    private final NodeInfo nodeInfo;
    private final AdmissionGate admission;
    private final UserInFlightGuard inFlight;
    private final SoldOutCache soldOut;
    private final ReservationStats stats;
    private final DataSource dataSource;
    private final ExpiryJob expiryJob;
    private final LatencyStats latency;

    public RuntimeController(NodeInfo nodeInfo, AdmissionGate admission, UserInFlightGuard inFlight,
            SoldOutCache soldOut, ReservationStats stats, DataSource dataSource, ExpiryJob expiryJob,
            LatencyStats latency) {
        this.nodeInfo = nodeInfo;
        this.admission = admission;
        this.inFlight = inFlight;
        this.soldOut = soldOut;
        this.stats = stats;
        this.dataSource = dataSource;
        this.expiryJob = expiryJob;
        this.latency = latency;
    }

    @GetMapping("/api/admin/runtime")
    Map<String, Object> runtime() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodeId", nodeInfo.nodeId());
        result.put("appVersion", nodeInfo.appVersion());
        result.put("admission", Map.of(
                "permits", admission.permits(),
                "inUse", admission.inUse(),
                "waiting", admission.waiting()));
        result.put("usersInFlight", inFlight.usersInFlight());
        result.put("soldOutCacheMillisLeft", soldOut.snapshot());
        result.put("connectionPool", poolStats());
        result.put("reservationResults", stats.snapshot());
        result.put("latency", latency.snapshot());
        Map<String, Object> expiry = new LinkedHashMap<>();
        expiry.put("enabled", expiryJob.enabled());
        expiry.put("released", expiryJob.releasedCount());
        expiry.put("failedRuns", expiryJob.failedRuns());
        expiry.put("lastRunAt", expiryJob.lastRunAt());
        expiry.put("lastError", expiryJob.lastError());
        result.put("expiry", expiry);
        return result;
    }

    private Map<String, Object> poolStats() {
        if (dataSource instanceof HikariDataSource hikari && hikari.getHikariPoolMXBean() != null) {
            HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
            return Map.of(
                    "max", hikari.getMaximumPoolSize(),
                    "active", pool.getActiveConnections(),
                    "idle", pool.getIdleConnections(),
                    "waiting", pool.getThreadsAwaitingConnection());
        }
        return Map.of();
    }
}
