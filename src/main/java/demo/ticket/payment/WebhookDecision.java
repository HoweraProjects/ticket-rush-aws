package demo.ticket.payment;

import java.time.Instant;

/**
 * 規格書第 5.3 節的判定表，寫成純函式方便單元測試邊界條件。
 * 輸入都是「取得訂單與付款列鎖之後」讀到的值，decisionTime 是取鎖後的資料庫時間。
 */
public final class WebhookDecision {

    public static final String SUCCEEDED = "payment.succeeded";
    public static final String FAILED = "payment.failed";

    public enum Outcome {
        APPLIED,
        LATE_REFUND_REQUIRED,
        IGNORED_NOT_PENDING,
        AMOUNT_MISMATCH
    }

    /**
     * @param newPaymentStatus 付款要改成的狀態；null 代表不變
     * @param confirmOrder     是否把訂單改為 CONFIRMED
     */
    public record Decision(Outcome outcome, String newPaymentStatus, String paymentReason, boolean confirmOrder) {
    }

    private WebhookDecision() {
    }

    public static Decision decide(String eventType, int eventAmount, String eventCurrency,
            String paymentStatus, int paymentAmount, String paymentCurrency,
            String orderStatus, Instant expiresAt, Instant decisionTime) {
        if (!"PENDING".equals(paymentStatus)) {
            return new Decision(Outcome.IGNORED_NOT_PENDING, null, null, false);
        }
        if (eventAmount != paymentAmount || !paymentCurrency.equals(eventCurrency)) {
            return new Decision(Outcome.AMOUNT_MISMATCH, "FAILED", "AMOUNT_MISMATCH", false);
        }
        if (FAILED.equals(eventType)) {
            // 訂單維持 HELD，期限內可以再付一次
            return new Decision(Outcome.APPLIED, "FAILED", "PROVIDER_DECLINED", false);
        }
        if ("HELD".equals(orderStatus) && decisionTime.isBefore(expiresAt)) {
            return new Decision(Outcome.APPLIED, "SUCCEEDED", null, true);
        }
        // 逾期才到的成功付款：不恢復票權，改成需退款；訂單若仍是 HELD，交給到期工作釋放
        String reason = "CONFIRMED".equals(orderStatus) ? "ALREADY_CONFIRMED" : "ORDER_EXPIRED";
        return new Decision(Outcome.LATE_REFUND_REQUIRED, "REFUND_REQUIRED", reason, false);
    }
}
