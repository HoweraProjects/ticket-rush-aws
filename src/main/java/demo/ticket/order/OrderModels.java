package demo.ticket.order;

import java.time.Instant;
import java.util.List;

public final class OrderModels {

    private OrderModels() {
    }

    /** 訂單目前狀態；userId 只用來檢查擁有者，不輸出。 */
    record OrderRow(long id, long userId, String status, long ticketTypeId, String ticketTypeName, long eventId,
            String eventName, int amount, String currency, Instant expiresAt, Instant createdAt,
            Instant confirmedAt, Instant expiredAt) {
    }

    public record PaymentSummary(String id, String status, String statusReason, int amount, String currency,
            Instant createdAt, Instant completedAt) {
    }

    public record OrderView(long id, String status, long ticketTypeId, String ticketTypeName, long eventId,
            String eventName, int amount, String currency, Instant expiresAt, Instant createdAt,
            Instant confirmedAt, Instant expiredAt, List<PaymentSummary> payments) {

        static OrderView of(OrderRow row, List<PaymentSummary> payments) {
            return new OrderView(row.id(), row.status(), row.ticketTypeId(), row.ticketTypeName(), row.eventId(),
                    row.eventName(), row.amount(), row.currency(), row.expiresAt(), row.createdAt(),
                    row.confirmedAt(), row.expiredAt(), payments);
        }
    }
}
