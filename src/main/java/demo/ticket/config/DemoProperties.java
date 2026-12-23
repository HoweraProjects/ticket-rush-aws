package demo.ticket.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 規格書第 9 節的 demo.* 設定；預設值與規格書一致。 */
@ConfigurationProperties("demo")
public record DemoProperties(
        String nodeId,
        String appVersion,
        @DefaultValue("10m") Duration holdDuration,
        @DefaultValue Admin admin,
        @DefaultValue Login login,
        @DefaultValue Security security,
        @DefaultValue Db db,
        @DefaultValue Reservation reservation,
        @DefaultValue Admission admission,
        @DefaultValue Cache cache,
        @DefaultValue Expiry expiry,
        @DefaultValue Webhook webhook,
        @DefaultValue SimProvider simProvider,
        String appBaseUrl,
        @DefaultValue FaultInjection faultInjection,
        @DefaultValue Latency latency,
        @DefaultValue Aws aws) {

    public record Admin(String initialPassword) {
    }

    public record Login(
            @DefaultValue("5") int maxFailures,
            @DefaultValue("1m") Duration window,
            @DefaultValue("1m") Duration lockDuration) {
    }

    /** 測試可調低 BCrypt 強度加快登入；正式環境維持 10。 */
    public record Security(@DefaultValue("10") int bcryptStrength) {
    }

    public record Db(
            @DefaultValue("2s") Duration lockTimeout,
            @DefaultValue("5s") Duration statementTimeout) {
    }

    public record Reservation(@DefaultValue("5s") Duration txTimeout) {
    }

    public record Admission(
            @DefaultValue("8") int permits,
            @DefaultValue("100ms") Duration acquireTimeout,
            @DefaultValue("1") int retryAfterSeconds,
            @DefaultValue("1") int perUserInFlight) {
    }

    public record Cache(
            @DefaultValue("10s") Duration eventListTtl,
            @DefaultValue("1s") Duration eventDetailTtl,
            @DefaultValue("10s") Duration ticketTypeTtl,
            @DefaultValue("2s") Duration soldOutTtl) {
    }

    /** 規格書第 5.4 節：每個節點定期釋放到期保留；多節點同時執行也安全。 */
    public record Expiry(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("5s") Duration interval,
            @DefaultValue("50") int batchSize) {
    }

    /** 模擬金流簽 webhook 用的 HMAC 金鑰。 */
    public record Webhook(String secret) {
    }

    /** 模擬金流送 webhook 失敗時的重送間隔（規格書第 7 節：2、5、10 秒）。 */
    public record SimProvider(@DefaultValue({"2s", "5s", "10s"}) List<Duration> retryDelays) {
    }

    public record FaultInjection(@DefaultValue("false") boolean enabled) {
    }

    /** 各節點在記憶體統計最近一段時間的請求耗時（展示控制台的 P95）；超過容量時只留最新的樣本。 */
    public record Latency(
            @DefaultValue("10s") Duration window,
            @DefaultValue("20000") int maxSamples) {
    }

    /** 展示控制台的 Auto Scaling 資訊：只在 EC2 上開啟（aws profile），本機沒有 AWS 憑證。 */
    public record Aws(
            @DefaultValue("false") boolean clusterInfoEnabled,
            @DefaultValue("5s") Duration clusterInfoCacheTtl) {
    }
}
