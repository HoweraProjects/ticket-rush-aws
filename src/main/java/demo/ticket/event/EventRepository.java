package demo.ticket.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import demo.ticket.common.Times;
import demo.ticket.event.EventModels.EventStatus;
import demo.ticket.event.EventModels.EventSummary;
import demo.ticket.event.EventModels.TicketTypeMeta;
import demo.ticket.event.EventModels.TicketTypeView;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class EventRepository {

    private final JdbcClient jdbc;

    public EventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insertEvent(String name, String venue, Instant saleStartAt, Instant saleEndAt) {
        return jdbc.sql("""
                        INSERT INTO event (name, venue, sale_start_at, sale_end_at, status)
                        VALUES (:name, :venue, :saleStartAt, :saleEndAt, 'PUBLISHED')
                        RETURNING id
                        """)
                .param("name", name)
                .param("venue", venue == null ? "" : venue)
                .param("saleStartAt", Times.toDb(saleStartAt))
                .param("saleEndAt", Times.toDb(saleEndAt))
                .query(Long.class)
                .single();
    }

    /** 建立票種與庫存；發布時 available = capacity，之後不提供修改容量的路徑。 */
    public void insertTicketType(long eventId, String name, int price, int capacity) {
        long ticketTypeId = jdbc.sql("""
                        INSERT INTO ticket_type (event_id, name, price_amount)
                        VALUES (:eventId, :name, :price)
                        RETURNING id
                        """)
                .param("eventId", eventId)
                .param("name", name)
                .param("price", price)
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO inventory (ticket_type_id, capacity, available)
                        VALUES (:ticketTypeId, :capacity, :capacity)
                        """)
                .param("ticketTypeId", ticketTypeId)
                .param("capacity", capacity)
                .update();
    }

    public boolean close(long eventId) {
        return jdbc.sql("UPDATE event SET status = 'CLOSED' WHERE id = :id")
                .param("id", eventId)
                .update() == 1;
    }

    public List<EventSummary> listPublished() {
        return jdbc.sql("""
                        SELECT id, name, venue, sale_start_at, sale_end_at, status
                        FROM event
                        WHERE status = 'PUBLISHED'
                        ORDER BY sale_start_at, id
                        LIMIT 100
                        """)
                .query(EventRepository::mapSummary)
                .list();
    }

    /** 管理頁用：含已結束販售的活動，最新的在前。 */
    public List<EventSummary> listAll(int limit) {
        return jdbc.sql("""
                        SELECT id, name, venue, sale_start_at, sale_end_at, status
                        FROM event
                        ORDER BY id DESC
                        LIMIT :limit
                        """)
                .param("limit", limit)
                .query(EventRepository::mapSummary)
                .list();
    }

    public Optional<EventSummary> findEvent(long eventId) {
        return jdbc.sql("""
                        SELECT id, name, venue, sale_start_at, sale_end_at, status
                        FROM event WHERE id = :id
                        """)
                .param("id", eventId)
                .query(EventRepository::mapSummary)
                .optional();
    }

    /** availableApprox 是無鎖讀取的參考值，最終以搶票交易為準。 */
    public List<TicketTypeView> findTicketTypes(long eventId) {
        return jdbc.sql("""
                        SELECT t.id, t.name, t.price_amount, t.currency, i.capacity, i.available
                        FROM ticket_type t
                        JOIN inventory i ON i.ticket_type_id = t.id
                        WHERE t.event_id = :eventId
                        ORDER BY t.id
                        """)
                .param("eventId", eventId)
                .query((rs, rowNum) -> new TicketTypeView(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getInt("price_amount"),
                        rs.getString("currency"),
                        rs.getInt("capacity"),
                        rs.getInt("available"),
                        rs.getInt("available") == 0))
                .list();
    }

    public Optional<TicketTypeMeta> findTicketTypeMeta(long ticketTypeId) {
        return jdbc.sql("""
                        SELECT t.id, t.event_id, t.price_amount, t.currency,
                               e.sale_start_at, e.sale_end_at, e.status
                        FROM ticket_type t
                        JOIN event e ON e.id = t.event_id
                        WHERE t.id = :id
                        """)
                .param("id", ticketTypeId)
                .query((rs, rowNum) -> new TicketTypeMeta(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getInt("price_amount"),
                        rs.getString("currency"),
                        Times.instant(rs, "sale_start_at"),
                        Times.instant(rs, "sale_end_at"),
                        EventStatus.valueOf(rs.getString("status"))))
                .optional();
    }

    private static EventSummary mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new EventSummary(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("venue"),
                Times.instant(rs, "sale_start_at"),
                Times.instant(rs, "sale_end_at"),
                EventStatus.valueOf(rs.getString("status")));
    }
}
