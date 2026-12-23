package demo.ticket.admin;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import demo.ticket.admin.ReconciliationService.Report;
import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.payment.PaymentController.PaymentView;
import demo.ticket.payment.PaymentRepository;
import demo.ticket.payment.PaymentService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節的管理者 API：對帳、付款列表（預設需退款）、標記已退款。 */
@RestController
public class AdminController {

    private static final Set<String> PAYMENT_STATUSES =
            Set.of("PENDING", "SUCCEEDED", "FAILED", "REFUND_REQUIRED", "REFUNDED");
    private static final int PAYMENT_LIST_LIMIT = 100;

    private final ReconciliationService reconciliation;
    private final PaymentRepository payments;
    private final PaymentService paymentService;

    public AdminController(ReconciliationService reconciliation, PaymentRepository payments,
            PaymentService paymentService) {
        this.reconciliation = reconciliation;
        this.payments = payments;
        this.paymentService = paymentService;
    }

    @GetMapping("/api/admin/reconciliation")
    Report reconcile(@RequestParam long eventId) {
        return reconciliation.reconcile(eventId);
    }

    @GetMapping("/api/admin/payments")
    List<PaymentView> payments(@RequestParam(defaultValue = "REFUND_REQUIRED") String status) {
        if (!PAYMENT_STATUSES.contains(status)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "未知的付款狀態：" + status);
        }
        return payments.findByStatus(status, PAYMENT_LIST_LIMIT).stream().map(PaymentView::of).toList();
    }

    @PostMapping("/api/admin/payments/{id}/mark-refunded")
    ResponseEntity<PaymentView> markRefunded(@PathVariable UUID id) {
        paymentService.markRefunded(id);
        return ResponseEntity.ok(payments.findById(id).map(PaymentView::of).orElseThrow());
    }
}
