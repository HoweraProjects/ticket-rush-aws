package demo.ticket.common;

import java.io.IOException;

import demo.ticket.common.LatencyStats.Kind;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 量測搶票與活動讀取請求在伺服器端的耗時（含登入檢查與資料庫，不含網路與 ALB），供展示控制台顯示 P95。
 * 只註冊在這兩類路徑上（見 WebConfig）。
 */
public class LatencyFilter extends OncePerRequestFilter {

    private final LatencyStats stats;

    public LatencyFilter(LatencyStats stats) {
        this.stats = stats;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Kind kind = kindOf(request);
        if (kind == null) {
            chain.doFilter(request, response);
            return;
        }
        long started = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            stats.record(kind, System.nanoTime() - started);
        }
    }

    private static Kind kindOf(HttpServletRequest request) {
        String path = request.getRequestURI();
        if ("POST".equals(request.getMethod()) && path.equals("/api/reservations")) {
            return Kind.RESERVATION;
        }
        if ("GET".equals(request.getMethod()) && path.startsWith("/api/events")) {
            return Kind.READ;
        }
        return null;
    }
}
