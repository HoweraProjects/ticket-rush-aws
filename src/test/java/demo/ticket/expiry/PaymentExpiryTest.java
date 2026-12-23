package demo.ticket.expiry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import demo.ticket.common.FaultInjector.Point;
import demo.ticket.common.InjectedFaultException;
import demo.ticket.support.AbstractPaymentTest;
import demo.ticket.support.TestHttpClient;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** C07（到期工作重複／同時執行）與 C08（付款與到期競爭）。 */
class PaymentExpiryTest extends AbstractPaymentTest {

    @Test
    void c07_concurrentExpiryWorkersReleaseEachOrderExactlyOnce() throws Exception {
        EventFixture event = createOnSaleEvent(100);
        insertOverdueHolds(event.firstType(), 100);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return expiryJob.runOnce();
                }));
            }
            start.countDown();
            int released = 0;
            for (Future<Integer> future : futures) {
                released += future.get();
            }
            assertThat(released).isGreaterThanOrEqualTo(100);
        } finally {
            pool.shutdownNow();
        }

        long expired = jdbc.sql("SELECT count(*) FROM ticket_order WHERE ticket_type_id = :id AND status = 'EXPIRED'")
                .param("id", event.firstType()).query(Long.class).single();
        assertThat(expired).isEqualTo(100);
        assertThat(available(event.firstType())).isEqualTo(100);
        assertReconciliationOk(event.eventId());
    }

    @Test
    void c07_failedExpiryBatchRollsBackAndTheNextRunFinishesTheJob() {
        EventFixture event = createOnSaleEvent(10);
        insertOverdueHolds(event.firstType(), 10);

        faults.armOnce(Point.EXPIRY_AFTER_ORDER_UPDATE);
        assertThatThrownBy(() -> expiryJob.runOnce()).isInstanceOf(InjectedFaultException.class);
        assertThat(available(event.firstType())).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM ticket_order WHERE ticket_type_id = :id AND status = 'HELD'")
                .param("id", event.firstType()).query(Long.class).single()).isEqualTo(10);

        expiryJob.runOnce();
        assertThat(available(event.firstType())).isEqualTo(10);
        assertReconciliationOk(event.eventId());
    }

    @Test
    void c08_paymentAfterTheOrderExpiredNeedsARefund() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pea");
        long orderId = holdTicket(buyer, event.firstType());
        String paymentId = newPayment(buyer, orderId);
        makeOverdue(orderId);
        expiryJob.runOnce();
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");

        String result = sendWebhook(eventJson(newEventId(), "payment.succeeded", paymentId, 1000))
                .stringField("result");

        assertThat(result).isEqualTo("LATE_REFUND_REQUIRED");
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUND_REQUIRED");
        assertThat(paymentReason(paymentId)).isEqualTo("ORDER_EXPIRED");
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
        assertThat(available(event.firstType())).isEqualTo(5);
        assertReconciliationOk(event.eventId());
    }

    @Test
    void c08_paymentAfterTheDeadlineButBeforeTheExpiryJobRunsIsStillLate() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("peb");
        long orderId = holdTicket(buyer, event.firstType());
        String paymentId = newPayment(buyer, orderId);
        makeOverdue(orderId);

        assertThat(sendWebhook(eventJson(newEventId(), "payment.succeeded", paymentId, 1000)).stringField("result"))
                .isEqualTo("LATE_REFUND_REQUIRED");
        assertThat(orderStatus(orderId)).isEqualTo("HELD");

        expiryJob.runOnce();
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
        assertThat(available(event.firstType())).isEqualTo(5);
        assertReconciliationOk(event.eventId());
    }

    @Test
    void c08_confirmedOrdersAreNeverReleased() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pec");
        long orderId = holdTicket(buyer, event.firstType());
        String paymentId = newPayment(buyer, orderId);
        sendWebhook(eventJson(newEventId(), "payment.succeeded", paymentId, 1000));
        makeOverdue(orderId);

        expiryJob.runOnce();

        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        assertThat(available(event.firstType())).isEqualTo(4);
        assertReconciliationOk(event.eventId());
    }

    /**
     * 20 張訂單在期限附近同時收到付款成功與到期工作：每張不是「已確認且付款成功」，
     * 就是「已過期且付款需退款」，不會兩者都發生，庫存也只回補過期的那些。
     */
    @Test
    void c08_raceBetweenPaymentAndExpiryNeverConfirmsAndReleasesTheSameTicket() throws Exception {
        EventFixture event = createOnSaleEvent(20);
        TestHttpClient buyer = buyer("ped");
        List<long[]> orders = new ArrayList<>();
        List<String> paymentIds = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long orderId = holdTicket(buyer, event.firstType());
            paymentIds.add(newPayment(buyer, orderId));
            orders.add(new long[] {orderId});
        }
        jdbc.sql("""
                UPDATE ticket_order SET expires_at = clock_timestamp() + interval '150 milliseconds'
                WHERE ticket_type_id = :id
                """).param("id", event.firstType()).update();

        ExecutorService pool = Executors.newFixedThreadPool(21);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                start.await();
                long until = System.nanoTime() + 600_000_000L;
                while (System.nanoTime() < until) {
                    expiryJob.runOnce();
                    Thread.sleep(5);
                }
                return null;
            }));
            for (String paymentId : paymentIds) {
                futures.add(pool.submit(() -> {
                    start.await();
                    Thread.sleep(ThreadLocalRandom.current().nextLong(100, 220));
                    return sendWebhook(eventJson(newEventId(), "payment.succeeded", paymentId, 1000));
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        expiryJob.runOnce();

        int expired = 0;
        for (int i = 0; i < orders.size(); i++) {
            String order = orderStatus(orders.get(i)[0]);
            String payment = paymentStatus(paymentIds.get(i));
            if ("CONFIRMED".equals(order)) {
                assertThat(payment).isEqualTo("SUCCEEDED");
            } else {
                assertThat(order).isEqualTo("EXPIRED");
                assertThat(payment).isEqualTo("REFUND_REQUIRED");
                expired++;
            }
        }
        assertThat(available(event.firstType())).isEqualTo(expired);
        assertReconciliationOk(event.eventId());
    }

    /** 直接寫入已逾期的 HELD 訂單，並同步扣掉庫存，維持守恆。 */
    private void insertOverdueHolds(long ticketTypeId, int count) {
        buyer("pex");
        long userId = jdbc.sql("SELECT id FROM app_user WHERE username = 'pex0001'").query(Long.class).single();
        jdbc.sql("""
                INSERT INTO ticket_order (user_id, request_key, payload_hash, ticket_type_id, amount, currency,
                                          status, expires_at, node_id)
                SELECT :userId, 'overdue-' || :ticketTypeId || '-' || g, 'hash', :ticketTypeId, 1000, 'TWD',
                       'HELD', clock_timestamp() - interval '1 second', 'test'
                FROM generate_series(1, :count) AS g
                """)
                .param("userId", userId)
                .param("ticketTypeId", ticketTypeId)
                .param("count", count)
                .update();
        jdbc.sql("UPDATE inventory SET available = available - :count WHERE ticket_type_id = :id")
                .param("count", count).param("id", ticketTypeId).update();
    }
}
