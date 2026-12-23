package demo.ticket.reservation;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import javax.sql.DataSource;

import demo.ticket.common.FaultInjector.Point;
import demo.ticket.reservation.ReservationStats.Outcome;
import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** 單一請求序列的搶票驗收：C03（依序）、C04、C05、C06、C10，以及各道關卡的拒絕原因。 */
class ReservationFlowTest extends AbstractReservationTest {

    @Autowired
    private DataSource dataSource;

    @Test
    void c03_sameKeySentTwentyTimesInSequenceCreatesOneOrder() {
        EventFixture event = createOnSaleEvent(10);
        TestHttpClient buyer = buyer("rfa");
        String key = newKey();

        Response first = reserve(buyer, key, event.firstType());
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.json()).containsEntry("result", "HELD").containsEntry("replayed", false);
        long orderId = first.longField("orderId");

        for (int i = 0; i < 19; i++) {
            Response again = reserve(buyer, key, event.firstType());
            assertThat(again.status()).isEqualTo(200);
            assertThat(again.longField("orderId")).isEqualTo(orderId);
            assertThat(again.json()).containsEntry("replayed", true).containsEntry("orderStatus", "HELD");
        }

        assertThat(available(event.firstType())).isEqualTo(9);
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertReconciled(event.eventId());
    }

    @Test
    void c04_sameKeyWithDifferentTicketTypeIsAConflict() {
        EventFixture event = createOnSaleEvent(10, 10);
        TestHttpClient buyer = buyer("rfb");
        String key = newKey();
        assertThat(reserve(buyer, key, event.ticketTypeIds().get(0)).status()).isEqualTo(201);

        Response conflict = reserve(buyer, key, event.ticketTypeIds().get(1));

        assertThat(conflict.status()).isEqualTo(422);
        assertThat(conflict.json()).containsEntry("code", "KEY_CONFLICT");
        assertThat(available(event.ticketTypeIds().get(0))).isEqualTo(9);
        assertThat(available(event.ticketTypeIds().get(1))).isEqualTo(10);
        assertThat(ordersFor(event.ticketTypeIds().get(1))).isZero();
        assertReconciled(event.eventId());
    }

    @Test
    void c05_failureAfterInventoryUpdateRollsBackEverything() {
        assertFailureBeforeCommitRollsBack(Point.RESERVATION_AFTER_INVENTORY_UPDATE, "rfc");
    }

    @Test
    void c05_failureAfterOrderInsertRollsBackEverything() {
        assertFailureBeforeCommitRollsBack(Point.RESERVATION_AFTER_ORDER_INSERT, "rfd");
    }

    private void assertFailureBeforeCommitRollsBack(Point point, String prefix) {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer(prefix);
        String key = newKey();

        faults.armOnce(point);
        Response failed = reserve(buyer, key, event.firstType());

        assertThat(failed.status()).isEqualTo(500);
        assertThat(available(event.firstType())).isEqualTo(5);
        assertThat(ordersFor(event.firstType())).isZero();

        Response retry = reserve(buyer, key, event.firstType());
        assertThat(retry.status()).isEqualTo(201);
        assertThat(available(event.firstType())).isEqualTo(4);
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertReconciled(event.eventId());
    }

    @Test
    void c06_responseLostAfterCommitIsRecoveredByRetryWithSameKey() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("rfe");
        String key = newKey();

        faults.armOnce(Point.RESERVATION_AFTER_COMMIT);
        Response lost = reserve(buyer, key, event.firstType());
        assertThat(lost.status()).isEqualTo(500);
        assertThat(available(event.firstType())).isEqualTo(4);

        Response retry = reserve(buyer, key, event.firstType());
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.json()).containsEntry("replayed", true);
        long committedOrderId = jdbc.sql("SELECT id FROM ticket_order WHERE ticket_type_id = :id")
                .param("id", event.firstType()).query(Long.class).single();
        assertThat(retry.longField("orderId")).isEqualTo(committedOrderId);
        assertThat(available(event.firstType())).isEqualTo(4);
        assertReconciled(event.eventId());
    }

    @Test
    void c10_retryAfterExpiryReplaysOriginalOrderWithCurrentStatus() {
        EventFixture event = createOnSaleEvent(3);
        TestHttpClient buyer = buyer("rff");
        String key = newKey();
        long orderId = reserve(buyer, key, event.firstType()).longField("orderId");

        expireOrder(orderId);
        Response retry = reserve(buyer, key, event.firstType());

        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.longField("orderId")).isEqualTo(orderId);
        assertThat(retry.json()).containsEntry("orderStatus", "EXPIRED").containsEntry("replayed", true);
        assertThat(available(event.firstType())).isEqualTo(3);
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertReconciled(event.eventId());
    }

    @Test
    void c10_soldOutIsNotStoredSoRetryWithSameKeyCanSucceedAfterRelease() {
        EventFixture event = createOnSaleEvent(1);
        TestHttpClient holder = buyer("rfg");
        TestHttpClient other = buyer("rfh");
        long holderOrder = reserve(holder, newKey(), event.firstType()).longField("orderId");

        String key = newKey();
        Response soldOut = reserve(other, key, event.firstType());
        assertThat(soldOut.status()).isEqualTo(409);
        assertThat(soldOut.json()).containsEntry("code", "SOLD_OUT");

        expireOrder(holderOrder);
        sleep(1_200); // 等本節點的售完快取（測試設定 1 秒）過期

        Response retry = reserve(other, key, event.firstType());
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.json()).containsEntry("replayed", false);
        assertThat(available(event.firstType())).isZero();
        assertReconciled(event.eventId());
    }

    @Test
    void notStartedIsRejectedBeforeTouchingTheDatabase() {
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        EventFixture event = createEvent(start, start.plus(1, ChronoUnit.DAYS), 5);
        TestHttpClient buyer = buyer("rfi");

        Response response = reserve(buyer, newKey(), event.firstType());

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.json()).containsEntry("code", "NOT_ON_SALE").containsEntry("reason", "NOT_STARTED");
        assertThat(ordersFor(event.firstType())).isZero();
    }

    @Test
    void closedEventRejectsNewPurchasesButStillReplaysExistingOnes() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("rfj");
        String heldKey = newKey();
        long orderId = reserve(buyer, heldKey, event.firstType()).longField("orderId");

        assertThat(admin().postJson("/api/admin/events/" + event.eventId() + "/close", null).status())
                .isEqualTo(200);

        Response replay = reserve(buyer, heldKey, event.firstType());
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.longField("orderId")).isEqualTo(orderId);

        Response fresh = reserve(buyer, newKey(), event.firstType());
        assertThat(fresh.status()).isEqualTo(409);
        assertThat(fresh.json()).containsEntry("code", "NOT_ON_SALE").containsEntry("reason", "ENDED");
    }

    @Test
    void soldOutCacheAnswersWithoutAnotherDatabaseTransaction() {
        EventFixture event = createOnSaleEvent(1);
        assertThat(reserve(buyer("rfk"), newKey(), event.firstType()).status()).isEqualTo(201);
        long dbSoldOutBefore = stats.count(Outcome.SOLD_OUT_DB);
        long cacheSoldOutBefore = stats.count(Outcome.SOLD_OUT_CACHE);

        TestHttpClient other = buyer("rfl");
        assertThat(reserve(other, newKey(), event.firstType()).status()).isEqualTo(409);
        assertThat(reserve(other, newKey(), event.firstType()).status()).isEqualTo(409);

        // 剛賣掉最後一張的那筆請求已設定售完快取，之後兩次都不必再進 DB 交易
        assertThat(stats.count(Outcome.SOLD_OUT_CACHE) - cacheSoldOutBefore).isEqualTo(2);
        assertThat(stats.count(Outcome.SOLD_OUT_DB)).isEqualTo(dbSoldOutBefore);
    }

    @Test
    void lockTimeoutAnswers503SoTheClientRetriesWithTheSameKey() throws Exception {
        EventFixture event = createOnSaleEvent(10);
        TestHttpClient buyer = buyer("rfn");
        String key = newKey();
        long busyBefore = stats.count(Outcome.BUSY_DB);

        // 另一個交易握住庫存列，搶票交易等到 lock_timeout（2 秒）就放棄
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT * FROM inventory WHERE ticket_type_id = " + event.firstType() + " FOR UPDATE");
            }

            Response busy = reserve(buyer, key, event.firstType());

            assertThat(busy.status()).as(busy.body()).isEqualTo(503);
            assertThat(busy.json()).containsEntry("code", "TEMPORARILY_BUSY").containsEntry("reason", "DB_TIMEOUT");
            assertThat(busy.header("Retry-After")).isEqualTo("1");
            holder.rollback();
        }
        assertThat(stats.count(Outcome.BUSY_DB) - busyBefore).isEqualTo(1);
        assertThat(available(event.firstType())).isEqualTo(10);

        Response retried = reserve(buyer, key, event.firstType());
        assertThat(retried.status()).isEqualTo(201);
        assertThat(available(event.firstType())).isEqualTo(9);
        assertReconciled(event.eventId());
    }

    @Test
    void requestValidationAndRoles() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("rfm");

        Response noKey = buyer.postJson("/api/reservations", "{\"ticketTypeId\":" + event.firstType() + "}");
        assertThat(noKey.status()).isEqualTo(400);

        assertThat(reserve(buyer, "short", event.firstType()).status()).isEqualTo(400);

        Response unknown = reserve(buyer, newKey(), 999_999_999L);
        assertThat(unknown.status()).isEqualTo(404);

        Response asAdmin = admin().postJson("/api/reservations", "{\"ticketTypeId\":" + event.firstType() + "}",
                Map.of("Idempotency-Key", newKey()));
        assertThat(asAdmin.status()).isEqualTo(403);
        assertThat(available(event.firstType())).isEqualTo(5);
    }
}
