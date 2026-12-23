package demo.ticket.common;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 規格書第 10 節：每個請求一行存取日誌，含 nodeId、requestId（MDC，來自 RequestIdFilter）、userId、方法、路徑、狀態碼、耗時、結果代碼。
 * 只記路徑，不記 query string、標頭與本文，所以不會出現密碼、session 或簽章。
 * 使用者由 Security 鏈內的 filter 記到請求上（見 SecurityConfig），結果代碼由 ApiErrors 與搶票 API 記錄。
 * 要關掉時設 logging.level.demo.ticket.access=WARN。
 */
public class AccessLogFilter extends OncePerRequestFilter {

    public static final String LOGGER_NAME = "demo.ticket.access";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    private static final String USER_ID_ATTRIBUTE = AccessLogFilter.class.getName() + ".userId";
    private static final String RESULT_ATTRIBUTE = AccessLogFilter.class.getName() + ".result";
    private static final String REASON_ATTRIBUTE = AccessLogFilter.class.getName() + ".reason";

    public static void recordUser(HttpServletRequest request, long userId) {
        request.setAttribute(USER_ID_ATTRIBUTE, userId);
    }

    public static void recordResult(HttpServletRequest request, String result, String reason) {
        request.setAttribute(RESULT_ATTRIBUTE, result);
        request.setAttribute(REASON_ATTRIBUTE, reason);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!log.isInfoEnabled()) {
            chain.doFilter(request, response);
            return;
        }
        long started = System.nanoTime();
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            // 例外一路丟出 filter 時，容器會回 500，此時 response 上的狀態碼還不是最後結果
            write(request, completed ? response.getStatus() : 500, System.nanoTime() - started);
        }
    }

    private static void write(HttpServletRequest request, int status, long elapsedNanos) {
        double durationMs = Math.round(elapsedNanos / 100_000.0) / 10.0;
        Object userId = request.getAttribute(USER_ID_ATTRIBUTE);
        Object result = request.getAttribute(RESULT_ATTRIBUTE);
        Object reason = request.getAttribute(REASON_ATTRIBUTE);
        String method = request.getMethod();
        String path = request.getRequestURI();

        LoggingEventBuilder event = log.atInfo()
                .addKeyValue("method", method)
                .addKeyValue("path", path)
                .addKeyValue("status", status)
                .addKeyValue("durationMs", durationMs);
        if (userId != null) {
            event = event.addKeyValue("userId", userId);
        }
        if (result != null) {
            event = event.addKeyValue("result", result);
        }
        if (reason != null) {
            event = event.addKeyValue("reason", reason);
        }
        // 訊息本身也帶齊欄位，純文字格式（本機）不必解析 key-value 也看得懂
        event.log("{} {} {} {}{} {}ms user={}", method, path, status,
                result != null ? result : "-", reason != null ? "/" + reason : "", durationMs,
                userId != null ? userId : "-");
    }
}
