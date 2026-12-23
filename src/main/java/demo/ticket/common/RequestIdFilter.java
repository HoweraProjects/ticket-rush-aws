package demo.ticket.common;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import demo.ticket.config.NodeInfo;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/** 規格書第 10 節：每個回應帶 X-Request-Id、X-Node-Id、X-App-Version，並把它們放進日誌 MDC。 */
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9=;:._-]{1,200}");

    private final NodeInfo nodeInfo;

    public RequestIdFilter(NodeInfo nodeInfo) {
        this.nodeInfo = nodeInfo;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = resolveRequestId(request);
        request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
        response.setHeader("X-Request-Id", requestId);
        response.setHeader("X-Node-Id", nodeInfo.nodeId());
        response.setHeader("X-App-Version", nodeInfo.appVersion());
        MDC.put("requestId", requestId);
        MDC.put("nodeId", nodeInfo.nodeId());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove("requestId");
            MDC.remove("nodeId");
        }
    }

    /** 優先沿用呼叫端或 ALB 帶來的識別碼，格式不安全就自行產生。 */
    private static String resolveRequestId(HttpServletRequest request) {
        for (String header : new String[] {"X-Request-Id", "X-Amzn-Trace-Id"}) {
            String value = request.getHeader(header);
            if (value != null && SAFE_ID.matcher(value).matches()) {
                return value;
            }
        }
        return UUID.randomUUID().toString();
    }

    public static String currentRequestId(HttpServletRequest request) {
        Object value = request.getAttribute(REQUEST_ID_ATTRIBUTE);
        return value != null ? value.toString() : null;
    }
}
