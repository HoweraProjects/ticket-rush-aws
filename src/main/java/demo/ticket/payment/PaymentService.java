package demo.ticket.payment;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import demo.ticket.common.ApiException;
import demo.ticket.common.DbTx;
import demo.ticket.common.ErrorCode;
import demo.ticket.common.FaultInjector;
import demo.ticket.common.FaultInjector.Point;
import demo.ticket.config.NodeInfo;
import demo.ticket.payment.PaymentRepository.LockedOrder;
import demo.ticket.payment.PaymentRepository.LockedPayment;
import demo.ticket.payment.PaymentRepository.PaymentRow;
import demo.ticket.payment.WebhookDecision.Decision;

import org.springframework.stereotype.Service;

/** 規格書第 5.2 節（建立付款）、第 5.3 節（處理 webhook）、管理者標記已退款。 */
@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final DbTx tx;
    private final FaultInjector faults;
    private final NodeInfo nodeInfo;

    public PaymentService(PaymentRepository payments, DbTx tx, FaultInjector faults, NodeInfo nodeInfo) {
        this.payments = payments;
        this.tx = tx;
        this.faults = faults;
        this.nodeInfo = nodeInfo;
    }

    public record CreatedPayment(UUID paymentId, long orderId, int amount, String currency, boolean created) {
    }

    /** 金流送來的事件內容。 */
    public record WebhookEvent(String eventId, String type, UUID paymentId, int amount, String currency) {
    }

    public CreatedPayment createPayment(long userId, long orderId) {
        return tx.execute(status -> {
            LockedOrder order = payments.lockOrder(orderId)
                    .filter(o -> o.userId() == userId)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
            if (!"HELD".equals(order.status())) {
                throw new ApiException(ErrorCode.ORDER_NOT_PAYABLE);
            }
            Instant decisionTime = payments.databaseNow();
            if (!decisionTime.isBefore(order.expiresAt())) {
                throw new ApiException(ErrorCode.ORDER_EXPIRED);
            }
            Optional<UUID> inserted = payments.insertPending(UUID.randomUUID(), orderId, order.amount(), order.currency());
            UUID paymentId = inserted.orElseGet(() -> payments.findPendingId(orderId).orElseThrow());
            return new CreatedPayment(paymentId, orderId, order.amount(), order.currency(), inserted.isPresent());
        });
    }

    /** 回傳 DUPLICATE 或第 5.3 節判定表的 outcome。 */
    public String handleWebhook(WebhookEvent event) {
        PaymentRow payment = payments.findById(event.paymentId())
                .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_ERROR, "找不到這筆付款"));
        long orderId = payment.orderId();

        return tx.execute(status -> {
            boolean firstTime = payments.insertEvent(event.eventId(), event.paymentId(), event.type(),
                    event.amount(), event.currency(), nodeInfo.nodeId());
            if (!firstTime) {
                return "DUPLICATE";
            }
            faults.hit(Point.WEBHOOK_AFTER_EVENT_INSERT);

            LockedOrder order = payments.lockOrder(orderId).orElseThrow();
            LockedPayment locked = payments.lockPayment(event.paymentId()).orElseThrow();
            Instant decisionTime = payments.databaseNow();

            Decision decision = WebhookDecision.decide(event.type(), event.amount(), event.currency(),
                    locked.status(), locked.amount(), locked.currency(),
                    order.status(), order.expiresAt(), decisionTime);
            if (decision.confirmOrder()) {
                payments.confirmOrder(orderId, decisionTime);
            }
            if (decision.newPaymentStatus() != null) {
                payments.updatePayment(event.paymentId(), decision.newPaymentStatus(), decision.paymentReason(),
                        decisionTime);
            }
            payments.setEventOutcome(event.eventId(), decision.outcome().name());
            return decision.outcome().name();
        });
    }

    /** 管理者在需退款列表按「標記已退款」；依鎖順序先鎖訂單再鎖付款。 */
    public void markRefunded(UUID paymentId) {
        PaymentRow payment = payments.findById(paymentId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        tx.execute(status -> {
            payments.lockOrder(payment.orderId()).orElseThrow();
            LockedPayment locked = payments.lockPayment(paymentId).orElseThrow();
            if (!"REFUND_REQUIRED".equals(locked.status())) {
                throw new ApiException(ErrorCode.PAYMENT_NOT_REFUNDABLE);
            }
            payments.updatePayment(paymentId, "REFUNDED", payment.statusReason(), payment.completedAt());
            return null;
        });
    }
}
