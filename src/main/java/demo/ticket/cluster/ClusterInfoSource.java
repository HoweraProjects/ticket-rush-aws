package demo.ticket.cluster;

/** 取得叢集狀態的來源；AWS 上由 {@link AwsClusterInfoSource} 提供，本機沒有實作。 */
public interface ClusterInfoSource {

    ClusterInfo fetch();
}
