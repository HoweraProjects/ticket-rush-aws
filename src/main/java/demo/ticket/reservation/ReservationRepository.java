package demo.ticket.reservation;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import demo.ticket.common.DbTx;
import demo.ticket.common.FaultInjector;
import demo.ticket.common.FaultInjector.Point;
import demo.ticket.common.Times;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 規格書第 5.1 節的 SQL：同一把 key 的查詢（第 ⑤ 步）與預約交易（第 ⑧ 步）。 */
@Repository
public class ReservationRepository {

    /** 預約交易的結果。 */
    public sealed interface TxOutcome {
        /** 取得保留；remaining 為扣量後的剩餘數，0 代表剛賣掉最後一張。 */
        record Held(long orderId, Instant expiresAt, int remaining) implements TxOutcome {
        }

        /** 條件扣量 0 列：已售完，交易已回滾。 */
        record SoldOut() implements TxOutcome {
        }

        /** 同一把 key 的另一個請求已先提交，交易已回滾（扣量一併撤銷）。 */
        record KeyTaken() implements TxOutcome {
        }
    }

    public record ExistingOrder(long id, String payloadHash, String status, Instant expiresAt) {
    }

    private final JdbcClient jdbc;
    private final DbTx tx;
    private final FaultInjector faults;

    public ReservationRepository(JdbcClient jdbc, DbTx tx, FaultInjector faults) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.faults = faults;
    }

    /** 第 ⑤ 步：交易外的單筆查詢。 */
    public Optional<ExistingOrder> findByKey(long userId, String requestKey) {
        return jdbc.sql("""
                        SELECT id, payload_hash, status, expires_at
                        FROM ticket_order
                        WHERE user_id = :userId AND request_key = :key
                        """)
                .param("userId", userId)
                .param("key", requestKey)
                .query((rs, rowNum) -> new ExistingOrder(
                        rs.getLong("id"),
                        rs.getString("payload_hash"),
                        rs.getString("status"),
                        Times.instant(rs, "expires_at")))
                .optional();
    }

    /** 第 ⑧ 步：條件扣量＋建立訂單，同一筆短交易。 */
    public TxOutcome reserve(long userId, String requestKey, String payloadHash, long ticketTypeId,
            int price, String currency, Duration holdDuration, String nodeId) {
        return tx.execute(status -> {
            Optional<Integer> remaining = jdbc.sql("""
                            UPDATE inventory
                            SET available = available - 1, updated_at = now()
                            WHERE ticket_type_id = :ticketTypeId AND available >= 1
                            RETURNING available
                            """)
                    .param("ticketTypeId", ticketTypeId)
                    .query(Integer.class)
                    .optional();
            if (remaining.isEmpty()) {
                status.setRollbackOnly();
                return new TxOutcome.SoldOut();
            }
            faults.hit(Point.RESERVATION_AFTER_INVENTORY_UPDATE);

            Optional<TxOutcome.Held> held = jdbc.sql("""
                            INSERT INTO ticket_order (user_id, request_key, payload_hash, ticket_type_id,
                                                      amount, currency, status, expires_at, node_id)
                            VALUES (:userId, :key, :payloadHash, :ticketTypeId,
                                    :price, :currency, 'HELD',
                                    clock_timestamp() + make_interval(secs => :holdSeconds), :nodeId)
                            ON CONFLICT (user_id, request_key) DO NOTHING
                            RETURNING id, expires_at
                            """)
                    .param("userId", userId)
                    .param("key", requestKey)
                    .param("payloadHash", payloadHash)
                    .param("ticketTypeId", ticketTypeId)
                    .param("price", price)
                    .param("currency", currency)
                    .param("holdSeconds", (double) holdDuration.toMillis() / 1000.0)
                    .param("nodeId", nodeId)
                    .query((rs, rowNum) -> new TxOutcome.Held(
                            rs.getLong("id"), Times.instant(rs, "expires_at"), remaining.get()))
                    .optional();
            if (held.isEmpty()) {
                status.setRollbackOnly();
                return new TxOutcome.KeyTaken();
            }
            faults.hit(Point.RESERVATION_AFTER_ORDER_INSERT);
            return held.get();
        });
    }
}
