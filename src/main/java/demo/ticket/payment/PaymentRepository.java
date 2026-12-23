package demo.ticket.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import demo.ticket.common.Times;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 規格書第 5.2、5.3 節的 SQL。鎖順序一律「訂單 → 付款」。
 * 列鎖用 FOR NO KEY UPDATE 而不是 FOR UPDATE：寫入 payment／payment_event 時，外鍵會對被參照的列加
 * KEY SHARE 鎖；FOR UPDATE 會和它衝突，造成兩筆交易互等而死鎖。我們從不修改主鍵，NO KEY UPDATE 已足以互斥。
 */
@Repository
public class PaymentRepository {

    record LockedOrder(long userId, String status, Instant expiresAt, int amount, String currency) {
    }

    /** 付款與其訂單的擁有者。 */
    public record PaymentRow(UUID id, long orderId, long orderUserId, int amount, String currency, String status,
            String statusReason, Instant createdAt, Instant completedAt) {
    }

    record LockedPayment(String status, int amount, String currency) {
    }

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<LockedOrder> lockOrder(long orderId) {
        return jdbc.sql("""
                        SELECT user_id, status, expires_at, amount, currency
                        FROM ticket_order WHERE id = :id FOR NO KEY UPDATE
                        """)
                .param("id", orderId)
                .query((rs, rowNum) -> new LockedOrder(
                        rs.getLong("user_id"),
                        rs.getString("status"),
                        Times.instant(rs, "expires_at"),
                        rs.getInt("amount"),
                        rs.getString("currency")))
                .optional();
    }

    Optional<LockedPayment> lockPayment(UUID paymentId) {
        return jdbc.sql("SELECT status, amount, currency FROM payment WHERE id = :id FOR NO KEY UPDATE")
                .param("id", paymentId)
                .query((rs, rowNum) -> new LockedPayment(
                        rs.getString("status"), rs.getInt("amount"), rs.getString("currency")))
                .optional();
    }

    /** 取得鎖之後另外取一次資料庫時間作為判定時間（規格書第 5.2、5.3 節）。 */
    Instant databaseNow() {
        return jdbc.sql("SELECT clock_timestamp() AS now")
                .query((rs, rowNum) -> Times.instant(rs, "now"))
                .single();
    }

    /** 一張訂單同時最多一筆待付款；已有就回傳 empty。 */
    Optional<UUID> insertPending(UUID paymentId, long orderId, int amount, String currency) {
        return jdbc.sql("""
                        INSERT INTO payment (id, order_id, amount, currency, status)
                        VALUES (:id, :orderId, :amount, :currency, 'PENDING')
                        ON CONFLICT (order_id) WHERE status = 'PENDING' DO NOTHING
                        RETURNING id
                        """)
                .param("id", paymentId)
                .param("orderId", orderId)
                .param("amount", amount)
                .param("currency", currency)
                .query(UUID.class)
                .optional();
    }

    Optional<UUID> findPendingId(long orderId) {
        return jdbc.sql("SELECT id FROM payment WHERE order_id = :orderId AND status = 'PENDING'")
                .param("orderId", orderId)
                .query(UUID.class)
                .optional();
    }

    public Optional<PaymentRow> findById(UUID paymentId) {
        return jdbc.sql("""
                        SELECT p.id, p.order_id, o.user_id, p.amount, p.currency, p.status, p.status_reason,
                               p.created_at, p.completed_at
                        FROM payment p JOIN ticket_order o ON o.id = p.order_id
                        WHERE p.id = :id
                        """)
                .param("id", paymentId)
                .query(PaymentRepository::mapPayment)
                .optional();
    }

    public List<PaymentRow> findByStatus(String status, int limit) {
        return jdbc.sql("""
                        SELECT p.id, p.order_id, o.user_id, p.amount, p.currency, p.status, p.status_reason,
                               p.created_at, p.completed_at
                        FROM payment p JOIN ticket_order o ON o.id = p.order_id
                        WHERE p.status = :status
                        ORDER BY p.created_at DESC
                        LIMIT :limit
                        """)
                .param("status", status)
                .param("limit", limit)
                .query(PaymentRepository::mapPayment)
                .list();
    }

    /** 事件去重：同一個 event_id 只會寫入一次；重複就回傳 false。 */
    boolean insertEvent(String eventId, UUID paymentId, String type, int amount, String currency, String nodeId) {
        return jdbc.sql("""
                        INSERT INTO payment_event (event_id, payment_id, event_type, amount, currency, node_id)
                        VALUES (:eventId, :paymentId, :type, :amount, :currency, :nodeId)
                        ON CONFLICT (event_id) DO NOTHING
                        RETURNING event_id
                        """)
                .param("eventId", eventId)
                .param("paymentId", paymentId)
                .param("type", type)
                .param("amount", amount)
                .param("currency", currency)
                .param("nodeId", nodeId)
                .query(String.class)
                .optional()
                .isPresent();
    }

    void setEventOutcome(String eventId, String outcome) {
        jdbc.sql("UPDATE payment_event SET outcome = :outcome WHERE event_id = :eventId")
                .param("outcome", outcome)
                .param("eventId", eventId)
                .update();
    }

    void updatePayment(UUID paymentId, String status, String reason, Instant completedAt) {
        jdbc.sql("""
                        UPDATE payment
                        SET status = :status, status_reason = :reason, completed_at = :completedAt
                        WHERE id = :id
                        """)
                .param("status", status)
                .param("reason", reason)
                .param("completedAt", Times.toDb(completedAt))
                .param("id", paymentId)
                .update();
    }

    void confirmOrder(long orderId, Instant decisionTime) {
        int updated = jdbc.sql("""
                        UPDATE ticket_order SET status = 'CONFIRMED', confirmed_at = :at
                        WHERE id = :id AND status = 'HELD'
                        """)
                .param("at", Times.toDb(decisionTime))
                .param("id", orderId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Order " + orderId + " was not HELD while locked");
        }
    }

    private static PaymentRow mapPayment(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new PaymentRow(
                rs.getObject("id", UUID.class),
                rs.getLong("order_id"),
                rs.getLong("user_id"),
                rs.getInt("amount"),
                rs.getString("currency"),
                rs.getString("status"),
                rs.getString("status_reason"),
                Times.instant(rs, "created_at"),
                Times.instant(rs, "completed_at"));
    }
}
