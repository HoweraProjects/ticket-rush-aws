package demo.ticket.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import demo.ticket.common.Times;
import demo.ticket.order.OrderModels.OrderRow;
import demo.ticket.order.OrderModels.PaymentSummary;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRepository {

    private static final String SELECT_ORDER = """
            SELECT o.id, o.user_id, o.status, o.ticket_type_id, t.name AS ticket_type_name,
                   e.id AS event_id, e.name AS event_name, o.amount, o.currency,
                   o.expires_at, o.created_at, o.confirmed_at, o.expired_at
            FROM ticket_order o
            JOIN ticket_type t ON t.id = o.ticket_type_id
            JOIN event e ON e.id = t.event_id
            """;

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<OrderRow> findById(long orderId) {
        return jdbc.sql(SELECT_ORDER + "WHERE o.id = :id")
                .param("id", orderId)
                .query(OrderRepository::mapOrder)
                .optional();
    }

    List<OrderRow> findLatestForUser(long userId, int limit) {
        return jdbc.sql(SELECT_ORDER + "WHERE o.user_id = :userId ORDER BY o.id DESC LIMIT :limit")
                .param("userId", userId)
                .param("limit", limit)
                .query(OrderRepository::mapOrder)
                .list();
    }

    List<PaymentSummary> findPayments(long orderId) {
        return jdbc.sql("""
                        SELECT id, status, status_reason, amount, currency, created_at, completed_at
                        FROM payment WHERE order_id = :orderId ORDER BY created_at
                        """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new PaymentSummary(
                        rs.getString("id"),
                        rs.getString("status"),
                        rs.getString("status_reason"),
                        rs.getInt("amount"),
                        rs.getString("currency"),
                        Times.instant(rs, "created_at"),
                        Times.instant(rs, "completed_at")))
                .list();
    }

    private static OrderRow mapOrder(ResultSet rs, int rowNum) throws SQLException {
        return new OrderRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("status"),
                rs.getLong("ticket_type_id"),
                rs.getString("ticket_type_name"),
                rs.getLong("event_id"),
                rs.getString("event_name"),
                rs.getInt("amount"),
                rs.getString("currency"),
                Times.instant(rs, "expires_at"),
                Times.instant(rs, "created_at"),
                Times.instant(rs, "confirmed_at"),
                Times.instant(rs, "expired_at"));
    }
}
