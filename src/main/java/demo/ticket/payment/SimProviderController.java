package demo.ticket.payment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.payment.PaymentRepository.PaymentRow;
import demo.ticket.user.CurrentUser;
import demo.ticket.user.Role;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 規格書第 7 節：模擬第三方金流。購票者在金流頁按「付款成功／失敗」，金流稍後以 webhook 通知我方。
 * 測試選項（延遲、重送、換事件 ID、改金額）只有管理者能用。
 */
@RestController
public class SimProviderController {

    private final PaymentRepository payments;
    private final WebhookDispatcher dispatcher;

    public SimProviderController(PaymentRepository payments, WebhookDispatcher dispatcher) {
        this.payments = payments;
        this.dispatcher = dispatcher;
    }

    @PostMapping("/sim-provider/payments/{id}/complete")
    ResponseEntity<Map<String, Object>> complete(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody CompleteRequest request) {
        boolean admin = user.role() == Role.ADMIN;
        PaymentRow payment = payments.findById(id)
                .filter(p -> p.orderUserId() == user.id() || admin)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        if (request.usesTestOptions() && !admin) {
            throw new ApiException(ErrorCode.FORBIDDEN, "測試選項只有管理者能用");
        }
        if (!"PENDING".equals(payment.status())) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_PENDING);
        }

        String type = request.outcome() == CompleteRequest.Result.SUCCEEDED
                ? WebhookDecision.SUCCEEDED : WebhookDecision.FAILED;
        int amount = Boolean.TRUE.equals(request.tamperAmount()) ? payment.amount() + 1 : payment.amount();
        Duration delay = Duration.ofSeconds(request.delaySeconds() == null ? 0 : request.delaySeconds());

        List<String> eventIds = new ArrayList<>();
        String eventId = newEventId();
        String body = eventJson(eventId, type, payment, amount);
        int copies = request.duplicateCount() == null ? 1 : request.duplicateCount();
        for (int i = 0; i < copies; i++) {
            dispatcher.dispatch(body, delay);
        }
        eventIds.add(eventId);
        if (Boolean.TRUE.equals(request.extraEventWithNewId())) {
            String extraId = newEventId();
            dispatcher.dispatch(eventJson(extraId, type, payment, amount), delay);
            eventIds.add(extraId);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("paymentId", id);
        response.put("eventIds", eventIds);
        response.put("deliveries", copies + (eventIds.size() - 1));
        response.put("delaySeconds", delay.toSeconds());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    private static String newEventId() {
        return "evt_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String eventJson(String eventId, String type, PaymentRow payment, int amount) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"paymentId\":\"" + payment.id()
                + "\",\"amount\":" + amount + ",\"currency\":\"" + payment.currency()
                + "\",\"createdAt\":\"" + Instant.now() + "\"}";
    }

    record CompleteRequest(
            @NotNull Result outcome,
            @Min(0) @Max(600) Integer delaySeconds,
            @Min(1) @Max(10) Integer duplicateCount,
            Boolean extraEventWithNewId,
            Boolean tamperAmount) {

        enum Result {
            SUCCEEDED,
            FAILED
        }

        boolean usesTestOptions() {
            return (delaySeconds != null && delaySeconds > 0)
                    || (duplicateCount != null && duplicateCount > 1)
                    || Boolean.TRUE.equals(extraEventWithNewId)
                    || Boolean.TRUE.equals(tamperAmount);
        }
    }
}
