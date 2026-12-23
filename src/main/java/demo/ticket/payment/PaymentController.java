package demo.ticket.payment;

import java.time.Instant;
import java.util.UUID;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.payment.PaymentRepository.PaymentRow;
import demo.ticket.payment.PaymentService.CreatedPayment;
import demo.ticket.user.CurrentUser;
import demo.ticket.user.Role;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節：建立付款、查詢付款。讀不到別人的資源一律回 404。 */
@RestController
public class PaymentController {

    private final PaymentService paymentService;
    private final PaymentRepository payments;

    public PaymentController(PaymentService paymentService, PaymentRepository payments) {
        this.paymentService = paymentService;
        this.payments = payments;
    }

    /** 201 新建；已有待付款時回 200 並沿用那一筆。 */
    @PostMapping("/api/orders/{orderId}/payments")
    ResponseEntity<PaymentCreatedResponse> create(@AuthenticationPrincipal CurrentUser user,
            @PathVariable long orderId) {
        CreatedPayment created = paymentService.createPayment(user.id(), orderId);
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(PaymentCreatedResponse.of(created));
    }

    @GetMapping("/api/payments/{id}")
    PaymentView get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return payments.findById(id)
                .filter(p -> p.orderUserId() == user.id() || user.role() == Role.ADMIN)
                .map(PaymentView::of)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    record PaymentCreatedResponse(UUID paymentId, long orderId, String status, int amount, String currency,
            String payUrl) {
        static PaymentCreatedResponse of(CreatedPayment p) {
            return new PaymentCreatedResponse(p.paymentId(), p.orderId(), "PENDING", p.amount(), p.currency(),
                    "/sim-pay.html?paymentId=" + p.paymentId());
        }
    }

    public record PaymentView(UUID id, long orderId, String status, String statusReason, int amount,
            String currency, Instant createdAt, Instant completedAt) {
        public static PaymentView of(PaymentRow p) {
            return new PaymentView(p.id(), p.orderId(), p.status(), p.statusReason(), p.amount(), p.currency(),
                    p.createdAt(), p.completedAt());
        }
    }
}
