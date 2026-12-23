package demo.ticket;

import java.util.List;

import demo.ticket.support.AbstractWebIntegrationTest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaMigrationTest extends AbstractWebIntegrationTest {

    @Test
    void flywayAppliesBothMigrations() {
        List<String> versions = jdbc.sql("""
                        SELECT version FROM flyway_schema_history
                        WHERE success ORDER BY installed_rank
                        """)
                .query(String.class)
                .list();

        assertThat(versions).containsExactly("1", "2");
    }

    @Test
    void allTablesFromTheSpecExist() {
        List<String> tables = jdbc.sql("""
                        SELECT lower(table_name) FROM information_schema.tables
                        WHERE table_schema = 'public' ORDER BY 1
                        """)
                .query(String.class)
                .list();

        assertThat(tables).contains(
                "app_user", "event", "ticket_type", "inventory", "ticket_order",
                "payment", "payment_event", "spring_session", "spring_session_attributes");
    }

    @Test
    void inventoryCannotExceedCapacity() {
        jdbc.sql("""
                INSERT INTO event (name, sale_start_at, sale_end_at, status)
                VALUES ('schema-test', now(), now() + interval '1 day', 'PUBLISHED')
                """).update();
        long eventId = jdbc.sql("SELECT max(id) FROM event").query(Long.class).single();
        long ticketTypeId = jdbc.sql("""
                        INSERT INTO ticket_type (event_id, name, price_amount)
                        VALUES (:eventId, 'A', 100) RETURNING id
                        """)
                .param("eventId", eventId)
                .query(Long.class)
                .single();

        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> jdbc.sql("""
                        INSERT INTO inventory (ticket_type_id, capacity, available)
                        VALUES (:id, 10, 11)
                        """)
                .param("id", ticketTypeId)
                .update());
    }
}
