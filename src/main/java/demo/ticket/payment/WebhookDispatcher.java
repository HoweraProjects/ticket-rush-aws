package demo.ticket.payment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import demo.ticket.config.DemoProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 模擬金流的送出佇列（規格書第 7 節）：延遲後把簽好的 webhook POST 到 demo.app-base-url；
 * 非 2xx 依 retry-delays 重送。佇列只在記憶體，節點在送出前停機則事件遺失，這是模擬的限制。
 */
@Component
public class WebhookDispatcher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final String PATH = "/api/payment-webhooks";

    private final WebhookSigner signer;
    private final DemoProperties properties;
    private final Environment environment;
    private final List<Duration> retryDelays;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "sim-provider-" + THREAD_COUNT.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicInteger THREAD_COUNT = new AtomicInteger();

    public WebhookDispatcher(WebhookSigner signer, DemoProperties properties, Environment environment) {
        this.signer = signer;
        this.properties = properties;
        this.environment = environment;
        this.retryDelays = properties.simProvider().retryDelays();
    }

    public void dispatch(String body, Duration delay) {
        scheduler.schedule(() -> deliver(body, 0), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void deliver(String body, int attempt) {
        int status = -1;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + PATH))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header(WebhookSigner.HEADER, signer.sign(body))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception e) {
            log.warn("Webhook delivery attempt {} failed: {}", attempt + 1, e.toString());
        }
        if (status >= 200 && status < 300) {
            return;
        }
        if (attempt < retryDelays.size()) {
            log.info("Webhook got HTTP {}, retrying in {}", status, retryDelays.get(attempt));
            scheduler.schedule(() -> deliver(body, attempt + 1), retryDelays.get(attempt).toMillis(),
                    TimeUnit.MILLISECONDS);
        } else {
            log.warn("Webhook gave up after {} attempts (last HTTP {})", attempt + 1, status);
        }
    }

    /** 沒設定 demo.app-base-url 時送到本機自己的埠（測試用隨機埠也適用）。 */
    private String baseUrl() {
        if (StringUtils.hasText(properties.appBaseUrl())) {
            return properties.appBaseUrl().replaceAll("/+$", "");
        }
        String port = environment.getProperty("local.server.port", environment.getProperty("server.port", "8080"));
        return "http://localhost:" + port;
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
