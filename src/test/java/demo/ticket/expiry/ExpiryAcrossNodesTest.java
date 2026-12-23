package demo.ticket.expiry;

import javax.sql.DataSource;

import demo.ticket.TicketApplication;
import demo.ticket.support.TestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C07（多節點）：兩個節點都開著自動到期工作，同時處理 200 筆到期保留，
 * 每筆只會被釋放一次、庫存只回補一次。
 */
class ExpiryAcrossNodesTest {

    private static ConfigurableApplicationContext nodeA;
    private static ConfigurableApplicationContext nodeB;

    @BeforeAll
    static void startTwoNodes() {
        nodeA = startNode("expiry-a");
        nodeB = startNode("expiry-b");
    }

    @AfterAll
    static void stopNodes() {
        if (nodeA != null) {
            nodeA.close();
        }
        if (nodeB != null) {
            nodeB.close();
        }
    }

    @Test
    void twoNodesReleaseTwoHundredOverdueHoldsExactlyOnce() throws InterruptedException {
        JdbcClient jdbc = JdbcClient.create(nodeA.getBean(DataSource.class));
        long ticketTypeId = createTicketTypeWithOverdueHolds(jdbc, 200);

        long deadline = System.nanoTime() + 20_000_000_000L;
        while (heldCount(jdbc, ticketTypeId) > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }

        assertThat(heldCount(jdbc, ticketTypeId)).isZero();
        assertThat(jdbc.sql("SELECT available FROM inventory WHERE ticket_type_id = :id")
                .param("id", ticketTypeId).query(Integer.class).single()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(*) FROM ticket_order WHERE ticket_type_id = :id AND status = 'EXPIRED'")
                .param("id", ticketTypeId).query(Long.class).single()).isEqualTo(200);

        ExpiryJob jobA = nodeA.getBean(ExpiryJob.class);
        ExpiryJob jobB = nodeB.getBean(ExpiryJob.class);
        assertThat(jobA.lastRunAt()).isNotNull();
        assertThat(jobB.lastRunAt()).isNotNull();
        assertThat(jobA.releasedCount() + jobB.releasedCount()).isGreaterThanOrEqualTo(200);
        assertThat(jobA.failedRuns() + jobB.failedRuns()).isZero();
    }

    private static long heldCount(JdbcClient jdbc, long ticketTypeId) {
        return jdbc.sql("SELECT count(*) FROM ticket_order WHERE ticket_type_id = :id AND status = 'HELD'")
                .param("id", ticketTypeId).query(Long.class).single();
    }

    private static long createTicketTypeWithOverdueHolds(JdbcClient jdbc, int count) {
        long eventId = jdbc.sql("""
                        INSERT INTO event (name, sale_start_at, sale_end_at, status)
                        VALUES ('expiry-nodes', now() - interval '1 hour', now() + interval '1 day', 'PUBLISHED')
                        RETURNING id
                        """).query(Long.class).single();
        long ticketTypeId = jdbc.sql("""
                        INSERT INTO ticket_type (event_id, name, price_amount) VALUES (:eventId, 'A', 1000)
                        RETURNING id
                        """).param("eventId", eventId).query(Long.class).single();
        jdbc.sql("INSERT INTO inventory (ticket_type_id, capacity, available) VALUES (:id, :count, 0)")
                .param("id", ticketTypeId).param("count", count).update();
        long userId = jdbc.sql("""
                        INSERT INTO app_user (username, password_hash, role)
                        VALUES ('expiry-nodes-' || :id, 'x', 'BUYER') RETURNING id
                        """).param("id", ticketTypeId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO ticket_order (user_id, request_key, payload_hash, ticket_type_id, amount, currency,
                                          status, expires_at, node_id)
                SELECT :userId, 'nodes-' || g, 'hash', :ticketTypeId, 1000, 'TWD', 'HELD',
                       clock_timestamp() - interval '1 second', 'test'
                FROM generate_series(1, :count) AS g
                """)
                .param("userId", userId)
                .param("ticketTypeId", ticketTypeId)
                .param("count", count)
                .update();
        return ticketTypeId;
    }

    private static ConfigurableApplicationContext startNode(String nodeId) {
        return new SpringApplicationBuilder(TicketApplication.class).run(
                "--server.port=0",
                "--spring.profiles.active=test",
                "--spring.datasource.url=" + TestDatabase.POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + TestDatabase.POSTGRES.getUsername(),
                "--spring.datasource.password=" + TestDatabase.POSTGRES.getPassword(),
                "--demo.node-id=" + nodeId,
                "--demo.expiry.enabled=true",
                "--demo.expiry.interval=100ms",
                "--demo.expiry.batch-size=5");
    }
}
