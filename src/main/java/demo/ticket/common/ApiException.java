package demo.ticket.common;

import org.springframework.http.HttpStatus;

/** 業務錯誤；由 GlobalExceptionHandler 轉成對應的 HTTP 狀態、錯誤代碼與 Retry-After。 */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final String reason;
    private final HttpStatus status;
    private final Integer retryAfterSeconds;

    public ApiException(ErrorCode code) {
        this(code, code.defaultMessage());
    }

    public ApiException(ErrorCode code, String message) {
        this(code, message, null, code.status(), null);
    }

    private ApiException(ErrorCode code, String message, String reason, HttpStatus status, Integer retryAfterSeconds) {
        super(message);
        this.code = code;
        this.reason = reason;
        this.status = status;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** 帶細分原因，例如 NOT_ON_SALE 的 NOT_STARTED／ENDED。 */
    public static ApiException withReason(ErrorCode code, String reason) {
        return new ApiException(code, code.defaultMessage(), reason, code.status(), null);
    }

    /** 准入拒絕：429（流量控制）或 503（DB 逾時），客戶端可用原 key 重試。 */
    public static ApiException busy(String reason, HttpStatus status, int retryAfterSeconds) {
        ErrorCode code = ErrorCode.TEMPORARILY_BUSY;
        return new ApiException(code, code.defaultMessage(), reason, status, retryAfterSeconds);
    }

    public ErrorCode code() {
        return code;
    }

    public String reason() {
        return reason;
    }

    public HttpStatus status() {
        return status;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
