package demo.ticket.payment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import demo.ticket.common.FaultInjector.Point;
import demo.ticket.support.AbstractPaymentTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** C09：重複事件、同一付款換事件 ID、金額不符、處理中途失敗後由金流重送；以及簽章檢查。 */
class WebhookTest extends AbstractPaymentTest {

    @Test
    void c09_sameEventDeliveredFiveTimesIsAppliedOnce() {
        Fixture f = pendingPayment("wha");
        String body = eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000);

        List<String> results = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Response response = sendWebhook(body);
            assertThat(response.status()).isEqualTo(200);
            results.add(response.stringField("result"));
        }

        assertThat(results).containsExactly("APPLIED", "DUPLICATE", "DUPLICATE", "DUPLICATE", "DUPLICATE");
        assertThat(eventOutcomes(f.paymentId())).containsExactly("APPLIED");
        assertThat(orderStatus(f.orderId())).isEqualTo("CONFIRMED");
        assertReconciliationOk(f.eventId());
    }

    @Test
    void c09_sameEventDeliveredConcurrentlyIsAppliedOnce() throws Exception {
        Fixture f = pendingPayment("whb");
        String body = eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000);

        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return sendWebhook(body).stringField("result");
                }));
            }
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get());
            }
            assertThat(results).filteredOn("APPLIED"::equals).hasSize(1);
            assertThat(results).filteredOn("DUPLICATE"::equals).hasSize(9);
        } finally {
            pool.shutdownNow();
        }
        assertThat(eventOutcomes(f.paymentId())).containsExactly("APPLIED");
        assertReconciliationOk(f.eventId());
    }

    @Test
    void c09_samePaymentWithANewEventIdIsIgnored() {
        Fixture f = pendingPayment("whc");
        assertThat(sendWebhook(eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000))
                .stringField("result")).isEqualTo("APPLIED");
        String confirmedAt = jdbc.sql("SELECT confirmed_at::text FROM ticket_order WHERE id = :id")
                .param("id", f.orderId()).query(String.class).single();

        Response second = sendWebhook(eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000));

        assertThat(second.stringField("result")).isEqualTo("IGNORED_NOT_PENDING");
        assertThat(eventOutcomes(f.paymentId())).containsExactly("APPLIED", "IGNORED_NOT_PENDING");
        assertThat(jdbc.sql("SELECT confirmed_at::text FROM ticket_order WHERE id = :id")
                .param("id", f.orderId()).query(String.class).single()).isEqualTo(confirmedAt);
        assertReconciliationOk(f.eventId());
    }

    /**
     * 同一筆付款的兩個不同事件同時到達：寫入 payment_event 時外鍵會對付款列加 KEY SHARE 鎖，
     * 若之後用 FOR UPDATE 鎖付款就會和另一筆交易互等而死鎖。改用 FOR NO KEY UPDATE 後兩筆都要一次成功。
     */
    @Test
    void c09_twoDifferentEventsForThePaymentArrivingTogetherDoNotDeadlock() throws Exception {
        for (int round = 0; round < 10; round++) {
            Fixture f = pendingPayment("whi");
            String first = eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000);
            String second = eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                Future<Response> a = pool.submit(() -> {
                    start.await();
                    return sendWebhook(first);
                });
                Future<Response> b = pool.submit(() -> {
                    start.await();
                    return sendWebhook(second);
                });
                start.countDown();
                assertThat(a.get().status()).as(a.get().body()).isEqualTo(200);
                assertThat(b.get().status()).as(b.get().body()).isEqualTo(200);
            } finally {
                pool.shutdownNow();
            }
            assertThat(eventOutcomes(f.paymentId())).containsExactlyInAnyOrder("APPLIED", "IGNORED_NOT_PENDING");
            assertThat(orderStatus(f.orderId())).isEqualTo("CONFIRMED");
        }
    }

    @Test
    void c09_duplicatesAndANewEventIdFromTheSimulatedProvider() {
        Fixture f = pendingPayment("whd");

        Response accepted = complete(admin(), f.paymentId(),
                "{\"outcome\":\"SUCCEEDED\",\"duplicateCount\":3,\"extraEventWithNewId\":true}");
        assertThat(accepted.status()).isEqualTo(202);
        assertThat(accepted.json()).containsEntry("deliveries", 4);

        await("both event ids recorded", () -> eventOutcomes(f.paymentId()).size() == 2);
        sleep(300); // 讓剩下的重複送達也處理完
        assertThat(eventOutcomes(f.paymentId())).containsExactlyInAnyOrder("APPLIED", "IGNORED_NOT_PENDING");
        assertThat(orderStatus(f.orderId())).isEqualTo("CONFIRMED");
        assertThat(paymentStatus(f.paymentId())).isEqualTo("SUCCEEDED");
        assertReconciliationOk(f.eventId());
    }

    @Test
    void c09_amountMismatchFailsThePaymentButKeepsTheHold() {
        Fixture f = pendingPayment("whe");

        complete(admin(), f.paymentId(), "{\"outcome\":\"SUCCEEDED\",\"tamperAmount\":true}");
        await("payment failed", () -> "FAILED".equals(paymentStatus(f.paymentId())));

        assertThat(paymentReason(f.paymentId())).isEqualTo("AMOUNT_MISMATCH");
        assertThat(eventOutcomes(f.paymentId())).containsExactly("AMOUNT_MISMATCH");
        assertThat(orderStatus(f.orderId())).isEqualTo("HELD");
        assertReconciliationOk(f.eventId());
    }

    @Test
    void c09_failureAfterRecordingTheEventIsRolledBackAndRetriedByTheProvider() {
        Fixture f = pendingPayment("whf");

        faults.armOnce(Point.WEBHOOK_AFTER_EVENT_INSERT);
        complete(f.buyer(), f.paymentId(), "{\"outcome\":\"SUCCEEDED\"}");
        await("order confirmed after retry", () -> "CONFIRMED".equals(orderStatus(f.orderId())));

        // 第一次送達在記錄事件後失敗並整筆回滾，所以事件只留下重送成功的那一筆
        assertThat(eventOutcomes(f.paymentId())).containsExactly("APPLIED");
        assertThat(paymentStatus(f.paymentId())).isEqualTo("SUCCEEDED");
        assertReconciliationOk(f.eventId());
    }

    @Test
    void c11_badOrMissingSignatureIsRejected() {
        Fixture f = pendingPayment("whg");
        String body = eventJson(newEventId(), "payment.succeeded", f.paymentId(), 1000);
        TestHttpClient anyone = newClient();

        Response wrong = anyone.postRaw("/api/payment-webhooks", body, Map.of(WebhookSigner.HEADER, "00ff"));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.json()).containsEntry("code", "BAD_SIGNATURE");

        Response missing = anyone.postRaw("/api/payment-webhooks", body, Map.of());
        assertThat(missing.status()).isEqualTo(401);

        String tampered = body.replace("1000", "1");
        Response reused = anyone.postRaw("/api/payment-webhooks", tampered,
                Map.of(WebhookSigner.HEADER, signer.sign(body)));
        assertThat(reused.status()).isEqualTo(401);

        assertThat(paymentStatus(f.paymentId())).isEqualTo("PENDING");
        assertThat(eventOutcomes(f.paymentId())).isEmpty();
    }

    @Test
    void malformedOrUnknownEventsAreValidationErrors() {
        Fixture f = pendingPayment("whh");

        assertThat(sendWebhook("{not json").status()).isEqualTo(400);
        assertThat(sendWebhook("{\"eventId\":\"e1\",\"type\":\"payment.refunded\",\"paymentId\":\"" + f.paymentId()
                + "\",\"amount\":1000,\"currency\":\"TWD\"}").status()).isEqualTo(400);
        assertThat(sendWebhook(eventJson(newEventId(), "payment.succeeded",
                "00000000-0000-0000-0000-000000000000", 1000)).status()).isEqualTo(400);
        assertThat(paymentStatus(f.paymentId())).isEqualTo("PENDING");
    }

    private record Fixture(long eventId, long orderId, String paymentId, TestHttpClient buyer) {
    }

    private Fixture pendingPayment(String prefix) {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer(prefix);
        long orderId = holdTicket(buyer, event.firstType());
        return new Fixture(event.eventId(), orderId, newPayment(buyer, orderId), buyer);
    }
}
