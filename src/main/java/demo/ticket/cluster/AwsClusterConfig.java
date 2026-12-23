package demo.ticket.cluster;

import java.time.Clock;

import demo.ticket.config.NodeInfo;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 只在 demo.aws.cluster-info-enabled=true（aws profile）時建立 AWS client。
 * 區域與憑證走 SDK 預設來源：容器的 AWS_REGION 環境變數，以及經 IMDSv2 取得的執行個體角色。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("demo.aws.cluster-info-enabled")
public class AwsClusterConfig {

    @Bean
    AutoScalingClient autoScalingClient() {
        return AutoScalingClient.create();
    }

    @Bean
    ElasticLoadBalancingV2Client elasticLoadBalancingV2Client() {
        return ElasticLoadBalancingV2Client.create();
    }

    @Bean
    ClusterInfoSource clusterInfoSource(AutoScalingClient autoScaling, ElasticLoadBalancingV2Client elb,
            NodeInfo nodeInfo, Clock clock) {
        return new AwsClusterInfoSource(autoScaling, elb, nodeInfo.nodeId(), clock);
    }
}
