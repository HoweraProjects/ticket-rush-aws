package demo.ticket.cluster;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Activity;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingInstanceDetails;
import software.amazon.awssdk.services.autoscaling.model.DescribeAutoScalingGroupsResponse;
import software.amazon.awssdk.services.autoscaling.model.DescribeAutoScalingInstancesResponse;
import software.amazon.awssdk.services.autoscaling.model.DescribeScalingActivitiesResponse;
import software.amazon.awssdk.services.autoscaling.model.Instance;
import software.amazon.awssdk.services.autoscaling.model.LifecycleState;
import software.amazon.awssdk.services.autoscaling.model.ScalingActivityStatusCode;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeTargetHealthResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealth;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 把 AWS API 的回應整理成展示控制台用的叢集狀態（AWS client 以 Mockito 模擬，不連 AWS）。 */
class AwsClusterInfoSourceTest {

    private static final Instant NOW = Instant.parse("2026-10-22T06:00:00Z");
    private static final String TG = "arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/t/1";

    private final AutoScalingClient autoScaling = mock(AutoScalingClient.class);
    private final ElasticLoadBalancingV2Client elb = mock(ElasticLoadBalancingV2Client.class);
    private final AwsClusterInfoSource source =
            new AwsClusterInfoSource(autoScaling, elb, "i-a", Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    @SuppressWarnings("unchecked")
    void desiredInServiceAndHealthyAreReportedSeparately() {
        when(autoScaling.describeAutoScalingInstances(any(Consumer.class))).thenReturn(
                DescribeAutoScalingInstancesResponse.builder().autoScalingInstances(
                        AutoScalingInstanceDetails.builder().instanceId("i-a").autoScalingGroupName("asg-1").build())
                        .build());
        when(autoScaling.describeAutoScalingGroups(any(Consumer.class))).thenReturn(
                DescribeAutoScalingGroupsResponse.builder().autoScalingGroups(AutoScalingGroup.builder()
                        .autoScalingGroupName("asg-1").minSize(1).desiredCapacity(3).maxSize(3)
                        .targetGroupARNs(TG)
                        .instances(
                                instance("i-a", LifecycleState.IN_SERVICE),
                                instance("i-b", LifecycleState.IN_SERVICE),
                                instance("i-c", LifecycleState.PENDING))
                        .build()).build());
        when(elb.describeTargetHealth(any(Consumer.class))).thenReturn(DescribeTargetHealthResponse.builder()
                .targetHealthDescriptions(
                        target("i-a", TargetHealthStateEnum.HEALTHY),
                        target("i-b", TargetHealthStateEnum.INITIAL),
                        target("i-old", TargetHealthStateEnum.DRAINING))
                .build());
        when(autoScaling.describeScalingActivities(any(Consumer.class))).thenReturn(
                DescribeScalingActivitiesResponse.builder().activities(Activity.builder()
                        .startTime(NOW.minusSeconds(60)).statusCode(ScalingActivityStatusCode.IN_PROGRESS)
                        .description("Launching a new EC2 instance: i-c").build()).build());

        ClusterInfo info = source.fetch();

        assertThat(info.available()).isTrue();
        assertThat(info.groupName()).isEqualTo("asg-1");
        assertThat(info.desiredCapacity()).isEqualTo(3);
        assertThat(info.inService()).isEqualTo(2);
        assertThat(info.healthyTargets()).isEqualTo(1);
        assertThat(info.instances()).extracting(ClusterInfo.Instance::instanceId)
                .containsExactly("i-a", "i-b", "i-c", "i-old");
        assertThat(info.instances()).filteredOn(i -> i.instanceId().equals("i-c")).singleElement()
                .satisfies(i -> {
                    assertThat(i.lifecycleState()).isEqualTo("Pending");
                    assertThat(i.targetState()).isNull();
                });
        assertThat(info.instances()).filteredOn(i -> i.instanceId().equals("i-old")).singleElement()
                .satisfies(i -> {
                    assertThat(i.lifecycleState()).isNull();
                    assertThat(i.targetState()).isEqualTo("draining");
                });
        assertThat(info.activities()).singleElement()
                .satisfies(a -> assertThat(a.description()).contains("Launching"));
        assertThat(info.fetchedAt()).isEqualTo(NOW);

        // group 名稱只查一次
        source.fetch();
        verify(autoScaling, times(1)).describeAutoScalingInstances(any(Consumer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void nodeOutsideAnAutoScalingGroupIsReportedAsUnavailable() {
        when(autoScaling.describeAutoScalingInstances(any(Consumer.class)))
                .thenReturn(DescribeAutoScalingInstancesResponse.builder().build());

        ClusterInfo info = source.fetch();

        assertThat(info.available()).isFalse();
        assertThat(info.reason()).contains("i-a");
    }

    private static Instance instance(String id, LifecycleState state) {
        return Instance.builder().instanceId(id).lifecycleState(state).healthStatus("Healthy").build();
    }

    private static TargetHealthDescription target(String id, TargetHealthStateEnum state) {
        return TargetHealthDescription.builder()
                .target(TargetDescription.builder().id(id).port(8080).build())
                .targetHealth(TargetHealth.builder().state(state).build())
                .build();
    }
}
