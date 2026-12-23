package demo.ticket.cluster;

import java.time.Instant;
import java.util.List;

/**
 * 展示控制台看的叢集狀態：Auto Scaling 的目標台數與每台的生命週期，加上 ALB 認定的健康狀態。
 * 「目標」與「可服務」分開呈現，才看得出擴容指令發出後多久真的多了服務能力。
 */
public record ClusterInfo(
        boolean available,
        String reason,
        String groupName,
        Integer minSize,
        Integer desiredCapacity,
        Integer maxSize,
        int inService,
        int healthyTargets,
        List<Instance> instances,
        List<Activity> activities,
        Instant fetchedAt) {

    /** lifecycleState 來自 ASG（Pending、InService、Terminating…）；targetState 來自 ALB（initial、healthy、draining…） */
    public record Instance(String instanceId, String lifecycleState, String healthStatus, String targetState) {
    }

    /** 最近的擴縮活動，例如「Launching a new EC2 instance」 */
    public record Activity(Instant startTime, Instant endTime, String status, String description) {
    }

    public static ClusterInfo unavailable(String reason, Instant now) {
        return new ClusterInfo(false, reason, null, null, null, null, 0, 0, List.of(), List.of(), now);
    }
}
