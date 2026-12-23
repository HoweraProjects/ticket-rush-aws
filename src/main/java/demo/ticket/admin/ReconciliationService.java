package demo.ticket.admin;

import java.time.Instant;
import java.util.List;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.common.Times;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 規格書第 5.5 節：在 REPEATABLE READ READ ONLY 交易中取得一致快照後對帳。 */
@Service
public class ReconciliationService {

    public record TicketTypeCheck(long ticketTypeId, int capacity, int available, long held, long confirmed,
            long diff, long overdueHeld) {
    }

    public record PaymentCheck(long confirmedWithoutOneSucceeded, long succeededWithoutConfirmed,
            long refundRequired, long pending) {
    }

    public record Report(long eventId, Instant checkedAt, boolean ok, List<TicketTypeCheck> ticketTypes,
            PaymentCheck payments) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;

    public ReconciliationService(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
    }

    public Report reconcile(long eventId) {
        return snapshot.execute(status -> {
            boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM event WHERE id = :id)")
                    .param("id", eventId).query(Boolean.class).single();
            if (!exists) {
                throw new ApiException(ErrorCode.NOT_FOUND);
            }
            Instant checkedAt = jdbc.sql("SELECT clock_timestamp() AS now")
                    .query((rs, rowNum) -> Times.instant(rs, "now")).single();

            List<TicketTypeCheck> types = jdbc.sql("""
                            SELECT i.ticket_type_id, i.capacity, i.available,
                                   count(o.id) FILTER (WHERE o.status = 'HELD')      AS held,
                                   count(o.id) FILTER (WHERE o.status = 'CONFIRMED') AS confirmed,
                                   count(o.id) FILTER (WHERE o.status = 'HELD'
                                       AND o.expires_at < clock_timestamp() - interval '60 seconds') AS overdue_held
                            FROM inventory i
                            JOIN ticket_type t ON t.id = i.ticket_type_id
                            LEFT JOIN ticket_order o ON o.ticket_type_id = i.ticket_type_id
                            WHERE t.event_id = :eventId
                            GROUP BY i.ticket_type_id, i.capacity, i.available
                            ORDER BY i.ticket_type_id
                            """)
                    .param("eventId", eventId)
                    .query((rs, rowNum) -> {
                        int capacity = rs.getInt("capacity");
                        int available = rs.getInt("available");
                        long held = rs.getLong("held");
                        long confirmed = rs.getLong("confirmed");
                        return new TicketTypeCheck(rs.getLong("ticket_type_id"), capacity, available, held,
                                confirmed, capacity - available - held - confirmed, rs.getLong("overdue_held"));
                    })
                    .list();

            PaymentCheck payments = jdbc.sql("""
                            SELECT
                              (SELECT count(*) FROM ticket_order o
                                 JOIN ticket_type t ON t.id = o.ticket_type_id
                                WHERE t.event_id = :eventId AND o.status = 'CONFIRMED'
                                  AND (SELECT count(*) FROM payment p
                                        WHERE p.order_id = o.id AND p.status = 'SUCCEEDED') <> 1)
                                AS confirmed_without_one_succeeded,
                              (SELECT count(*) FROM payment p
                                 JOIN ticket_order o ON o.id = p.order_id
                                 JOIN ticket_type t ON t.id = o.ticket_type_id
                                WHERE t.event_id = :eventId AND p.status = 'SUCCEEDED' AND o.status <> 'CONFIRMED')
                                AS succeeded_without_confirmed,
                              (SELECT count(*) FROM payment p
                                 JOIN ticket_order o ON o.id = p.order_id
                                 JOIN ticket_type t ON t.id = o.ticket_type_id
                                WHERE t.event_id = :eventId AND p.status = 'REFUND_REQUIRED') AS refund_required,
                              (SELECT count(*) FROM payment p
                                 JOIN ticket_order o ON o.id = p.order_id
                                 JOIN ticket_type t ON t.id = o.ticket_type_id
                                WHERE t.event_id = :eventId AND p.status = 'PENDING') AS pending
                            """)
                    .param("eventId", eventId)
                    .query((rs, rowNum) -> new PaymentCheck(
                            rs.getLong("confirmed_without_one_succeeded"),
                            rs.getLong("succeeded_without_confirmed"),
                            rs.getLong("refund_required"),
                            rs.getLong("pending")))
                    .single();

            boolean ok = types.stream().allMatch(t -> t.diff() == 0 && t.overdueHeld() == 0)
                    && payments.confirmedWithoutOneSucceeded() == 0
                    && payments.succeededWithoutConfirmed() == 0;
            return new Report(eventId, checkedAt, ok, types, payments);
        });
    }
}
