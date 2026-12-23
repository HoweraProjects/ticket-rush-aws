package demo.ticket.common;

import org.springframework.http.HttpStatus;

/** 規格書第 6.2 節的錯誤代碼；後續模組再往下加。 */
public enum ErrorCode {

    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "請求格式錯誤"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "請先登入"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "帳號或密碼錯誤"),
    BAD_SIGNATURE(HttpStatus.UNAUTHORIZED, "webhook 簽章不符"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "沒有權限"),
    CSRF_INVALID(HttpStatus.FORBIDDEN, "CSRF token 缺少或無效"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "找不到資源"),
    SOLD_OUT(HttpStatus.CONFLICT, "已售完"),
    NOT_ON_SALE(HttpStatus.CONFLICT, "目前不在販售時間"),
    ORDER_EXPIRED(HttpStatus.CONFLICT, "保留已逾期"),
    ORDER_NOT_PAYABLE(HttpStatus.CONFLICT, "訂單目前無法付款"),
    PAYMENT_NOT_PENDING(HttpStatus.CONFLICT, "這筆付款已完成，不能再操作"),
    PAYMENT_NOT_REFUNDABLE(HttpStatus.CONFLICT, "這筆付款不是需退款狀態"),
    KEY_CONFLICT(HttpStatus.valueOf(422), "同一個 Idempotency-Key 已用於不同的購買內容"),
    LOGIN_LOCKED(HttpStatus.TOO_MANY_REQUESTS, "登入失敗次數過多，請稍後再試"),
    TEMPORARILY_BUSY(HttpStatus.TOO_MANY_REQUESTS, "目前人數過多，請稍後再試"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "系統錯誤");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
