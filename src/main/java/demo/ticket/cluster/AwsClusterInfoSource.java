package demo.ticket.cluster;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingInstanceDetails;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription;

/**
 * 從 AWS API 讀叢集狀態：用本節點的 instance ID（DEMO_NODE_ID）找出所屬的 Auto Scaling group，
 * 再讀 group 的台數與執行個體、第一個 target group 的健康狀態，以及最近的擴縮活動。
 * 需要 IAM 權限：autoscaling:DescribeAutoScalingInstances、DescribeAutoScalingGroups、DescribeScalingActivities，
 * elasticloadbalancing:DescribeTargetHealth（infra/cloudformation/app.yaml）。
 */
public class AwsClusterInfoSource implements ClusterInfoSource {

    private static final int RECENT_ACTIVITIES = 10;

    private final AutoScalingClient autoScaling;
    private final ElasticLoadBalancingV2Client elb;
    private final String instanceId;
    private final Clock clock;
    private volatile String groupName;

    public AwsClusterInfoSource(AutoScalingClient autoScaling, ElasticLoadBalancingV2Client elb, String instanceId,
            Clock clock) {
        this.autoScaling = autoScaling;
        this.elb = elb;
        this.instanceId = instanceId;
        this.clock = clock;
    }

    @Override
    public ClusterInfo fetch() {
        String name = groupName();
        if (name == null) {
            return ClusterInfo.unavailable("本節點（" + instanceId + "）不在 Auto Scaling group 裡", clock.instant());
        }
        List<AutoScalingGroup> groups = autoScaling.describeAutoScalingGroups(r -> r.autoScalingGroupNames(name))
                .autoScalingGroups();
        if (groups.isEmpty()) {
            return ClusterInfo.unavailable("找不到 Auto Scaling group " + name, clock.instant());
        }
        AutoScalingGroup group = groups.get(0);

        Map<String, String> targetStates = new LinkedHashMap<>();
        if (!group.targetGroupARNs().isEmpty()) {
            String targetGroupArn = group.targetGroupARNs().get(0);
            for (TargetHealthDescription description
                    : elb.describeTargetHealth(r -> r.targetGroupArn(targetGroupArn)).targetHealthDescriptions()) {
                targetStates.put(description.target().id(), description.targetHealth().stateAsString());
            }
        }

        List<ClusterInfo.Instance> instances = new ArrayList<>();
        for (var instance : group.instances()) {
            instances.add(new ClusterInfo.Instance(instance.instanceId(), instance.lifecycleStateAsString(),
                    instance.healthStatus(), targetStates.remove(instance.instanceId())));
        }
        // 已離開 group 但還在 target group 裡（例如正在 draining）的執行個體也列出來
        targetStates.forEach((id, state) -> instances.add(new ClusterInfo.Instance(id, null, null, state)));
        instances.sort(Comparator.comparing(ClusterInfo.Instance::instanceId));

        List<ClusterInfo.Activity> activities = autoScaling
                .describeScalingActivities(r -> r.autoScalingGroupName(name).maxRecords(RECENT_ACTIVITIES))
                .activities().stream()
                .map(a -> new ClusterInfo.Activity(a.startTime(), a.endTime(), a.statusCodeAsString(), a.description()))
                .toList();

        int inService = (int) instances.stream().filter(i -> "InService".equals(i.lifecycleState())).count();
        int healthy = (int) instances.stream().filter(i -> "healthy".equals(i.targetState())).count();
        return new ClusterInfo(true, null, name, group.minSize(), group.desiredCapacity(), group.maxSize(),
                inService, healthy, instances, activities, clock.instant());
    }

    /** group 名稱在執行個體的一生中不會變，查到一次就記住。 */
    private String groupName() {
        if (groupName == null) {
            List<AutoScalingInstanceDetails> found = autoScaling
                    .describeAutoScalingInstances(r -> r.instanceIds(instanceId)).autoScalingInstances();
            groupName = found.isEmpty() ? null : found.get(0).autoScalingGroupName();
        }
        return groupName;
    }
}
