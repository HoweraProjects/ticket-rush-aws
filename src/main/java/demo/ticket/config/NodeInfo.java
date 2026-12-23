package demo.ticket.config;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 本節點的識別資訊；EC2 上 nodeId 由 user data 帶入 instance ID。 */
@Component
public class NodeInfo {

    private final String nodeId;
    private final String appVersion;

    public NodeInfo(DemoProperties properties) {
        this.nodeId = StringUtils.hasText(properties.nodeId()) ? properties.nodeId() : localHostName();
        this.appVersion = StringUtils.hasText(properties.appVersion()) ? properties.appVersion() : "dev";
    }

    public String nodeId() {
        return nodeId;
    }

    public String appVersion() {
        return appVersion;
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
