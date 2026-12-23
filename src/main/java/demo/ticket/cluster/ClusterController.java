package demo.ticket.cluster;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import demo.ticket.config.DemoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /api/admin/cluster：展示控制台的 Auto Scaling 目標台數、各執行個體狀態與 ALB 健康狀態。
 * 每個節點快取幾秒，控制台經 ALB 輪詢時不會頻繁呼叫 AWS API。本機沒有來源時回 available=false。
 */
@RestController
public class ClusterController {

    private static final Logger log = LoggerFactory.getLogger(ClusterController.class);

    private final ObjectProvider<ClusterInfoSource> source;
    private final Clock clock;
    private final Duration cacheTtl;
    private ClusterInfo cached;
    private Instant cachedAt;

    public ClusterController(ObjectProvider<ClusterInfoSource> source, Clock clock, DemoProperties properties) {
        this.source = source;
        this.clock = clock;
        this.cacheTtl = properties.aws().clusterInfoCacheTtl();
    }

    @GetMapping("/api/admin/cluster")
    synchronized ClusterInfo cluster() {
        Instant now = clock.instant();
        ClusterInfoSource available = source.getIfAvailable();
        if (available == null) {
            return ClusterInfo.unavailable("本機執行，沒有 Auto Scaling 資訊（上 AWS 後顯示）", now);
        }
        if (cached != null && now.isBefore(cachedAt.plus(cacheTtl))) {
            return cached;
        }
        try {
            cached = available.fetch();
        } catch (RuntimeException e) {
            log.warn("Reading cluster state from AWS failed: {}", e.toString());
            cached = ClusterInfo.unavailable("讀取 AWS 失敗：" + e.getMessage(), now);
        }
        cachedAt = now;
        return cached;
    }
}
