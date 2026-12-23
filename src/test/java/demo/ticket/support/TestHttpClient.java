package demo.ticket.support;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.boot.json.JsonParserFactory;

/**
 * 模擬瀏覽器與 k6 的行為：保存 cookie、先取得 CSRF token、寫入請求帶 X-XSRF-TOKEN。
 * 不依賴 Spring 的測試用 HTTP 工具，走的是真正的 HTTP 連線；可以多執行緒共用。
 */
public final class TestHttpClient {

    private final String baseUrl;
    private final CookieManager cookies;
    private final HttpClient http;

    public TestHttpClient(String baseUrl) {
        this(baseUrl, null);
    }

    /** 傳入另一個 client 的 cookie，就能模擬同一個瀏覽器的請求落到不同節點。 */
    public TestHttpClient(String baseUrl, TestHttpClient shareCookiesWith) {
        this.baseUrl = baseUrl;
        this.cookies = shareCookiesWith != null
                ? shareCookiesWith.cookies
                : new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.http = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public Response get(String path) {
        return get(path, Map.of());
    }

    public Response get(String path, Map<String, String> headers) {
        return send(HttpRequest.newBuilder(uri(path)).GET(), headers);
    }

    /** 帶 CSRF token 的 JSON POST；沒有 token 時先呼叫 /api/csrf。 */
    public Response postJson(String path, String json) {
        return postJson(path, json, Map.of());
    }

    public Response postJson(String path, String json, Map<String, String> headers) {
        return sendJson("POST", path, json, headers, true);
    }

    public Response postJsonWithoutCsrf(String path, String json) {
        return sendJson("POST", path, json, Map.of(), false);
    }

    /** 不帶 CSRF、不需登入的 POST，例如模擬金流打 webhook。 */
    public Response postRaw(String path, String body, Map<String, String> headers) {
        return sendJson("POST", path, body, headers, false);
    }

    /** 任意方法（例如 PUT、PATCH），帶 CSRF token。 */
    public Response sendJson(String method, String path, String json) {
        return sendJson(method, path, json, Map.of(), true);
    }

    private Response sendJson(String method, String path, String json, Map<String, String> headers,
            boolean withCsrf) {
        Map<String, String> all = new HashMap<>(headers);
        if (withCsrf) {
            all.put("X-XSRF-TOKEN", ensureCsrfToken());
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .method(method, json == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        return send(builder, all);
    }

    private String ensureCsrfToken() {
        return csrfToken().orElseGet(() -> {
            get("/api/csrf");
            return csrfToken().orElseThrow(() -> new IllegalStateException("No XSRF-TOKEN cookie"));
        });
    }

    public Optional<String> csrfToken() {
        return cookie("XSRF-TOKEN");
    }

    public Optional<String> cookie(String name) {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals(name) && !c.getValue().isEmpty())
                .map(HttpCookie::getValue)
                .findFirst();
    }

    private Response send(HttpRequest.Builder builder, Map<String, String> headers) {
        builder.header("Accept", "application/json").timeout(Duration.ofSeconds(10));
        headers.forEach(builder::header);
        try {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body(), response);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private URI uri(String path) {
        return URI.create(baseUrl + path);
    }

    public record Response(int status, String body, HttpResponse<String> raw) {

        public Map<String, Object> json() {
            return JsonParserFactory.getJsonParser().parseMap(body);
        }

        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        public long longField(String name) {
            return ((Number) json().get(name)).longValue();
        }

        public String stringField(String name) {
            Object value = json().get(name);
            return value == null ? null : value.toString();
        }
    }
}
