package demo.ticket.payment;

import java.time.Instant;

import demo.ticket.payment.WebhookDecision.Decision;
import demo.ticket.payment.WebhookDecision.Outcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 規格書第 5.3 節判定表，含 decision_time 等於期限的邊界（C08）。 */
class WebhookDecisionTest {

    private static final Instant EXPIRES = Instant.parse("2026-10-21T12:00:00Z");

    private static Decision succeeded(String paymentStatus, String orderStatus, Instant decisionTime) {
        return WebhookDecision.decide(WebhookDecision.SUCCEEDED, 1000, "TWD", paymentStatus, 1000, "TWD",
                orderStatus, EXPIRES, decisionTime);
    }

    @Test
    void successBeforeTheDeadlineConfirms() {
        Decision decision = succeeded("PENDING", "HELD", EXPIRES.minusNanos(1_000));

        assertThat(decision.outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(decision.newPaymentStatus()).isEqualTo("SUCCEEDED");
        assertThat(decision.confirmOrder()).isTrue();
    }

    @Test
    void successExactlyAtTheDeadlineIsLate() {
        Decision decision = succeeded("PENDING", "HELD", EXPIRES);

        assertThat(decision.outcome()).isEqualTo(Outcome.LATE_REFUND_REQUIRED);
        assertThat(decision.newPaymentStatus()).isEqualTo("REFUND_REQUIRED");
        assertThat(decision.paymentReason()).isEqualTo("ORDER_EXPIRED");
        assertThat(decision.confirmOrder()).isFalse();
    }

    @Test
    void successAfterTheOrderExpiredIsLate() {
        assertThat(succeeded("PENDING", "EXPIRED", EXPIRES.minusSeconds(5)).outcome())
                .isEqualTo(Outcome.LATE_REFUND_REQUIRED);
    }

    @Test
    void nonPendingPaymentIsIgnored() {
        for (String status : new String[] {"SUCCEEDED", "FAILED", "REFUND_REQUIRED", "REFUNDED"}) {
            Decision decision = succeeded(status, "HELD", EXPIRES.minusSeconds(5));
            assertThat(decision.outcome()).as(status).isEqualTo(Outcome.IGNORED_NOT_PENDING);
            assertThat(decision.newPaymentStatus()).isNull();
            assertThat(decision.confirmOrder()).isFalse();
        }
    }

    @Test
    void amountOrCurrencyMismatchFailsThePayment() {
        Decision wrongAmount = WebhookDecision.decide(WebhookDecision.SUCCEEDED, 999, "TWD", "PENDING", 1000, "TWD",
                "HELD", EXPIRES, EXPIRES.minusSeconds(5));
        Decision wrongCurrency = WebhookDecision.decide(WebhookDecision.SUCCEEDED, 1000, "USD", "PENDING", 1000,
                "TWD", "HELD", EXPIRES, EXPIRES.minusSeconds(5));

        assertThat(wrongAmount.outcome()).isEqualTo(Outcome.AMOUNT_MISMATCH);
        assertThat(wrongCurrency.outcome()).isEqualTo(Outcome.AMOUNT_MISMATCH);
        assertThat(wrongAmount.confirmOrder()).isFalse();
    }

    @Test
    void failedEventKeepsTheOrderHeld() {
        Decision decision = WebhookDecision.decide(WebhookDecision.FAILED, 1000, "TWD", "PENDING", 1000, "TWD",
                "HELD", EXPIRES, EXPIRES.minusSeconds(5));

        assertThat(decision.newPaymentStatus()).isEqualTo("FAILED");
        assertThat(decision.confirmOrder()).isFalse();
    }
}
