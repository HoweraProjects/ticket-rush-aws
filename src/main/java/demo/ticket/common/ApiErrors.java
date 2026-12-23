package demo.ticket.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import demo.ticket.config.NodeInfo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

/** 產生統一格式的錯誤回應。 */
@Component
public class ApiErrors {

    private final NodeInfo nodeInfo;

    public ApiErrors(NodeInfo nodeInfo) {
        this.nodeInfo = nodeInfo;
    }

    public ApiError of(ErrorCode code, HttpServletRequest request) {
        return of(code, code.defaultMessage(), request);
    }

    public ApiError of(ErrorCode code, String message, HttpServletRequest request) {
        return of(code, message, null, request);
    }

    public ApiError of(ErrorCode code, String message, String reason, HttpServletRequest request) {
        AccessLogFilter.recordResult(request, code.name(), reason);
        return new ApiError(code.name(), message, reason, RequestIdFilter.currentRequestId(request), nodeInfo.nodeId());
    }

    public void write(ErrorCode code, HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(code.status().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(of(code, request).toJson());
    }
}
