package demo.ticket.reservation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import demo.ticket.reservation.ReservationRepository.TxOutcome;
import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** 併發驗收：C01、C02、C03（同時），以及資料庫層級的同一把 key 競爭。 */
class ReservationConcurrencyTest extends AbstractReservationTest {

    @Autowired
    ReservationRepository repository;

    @Test
    void c01_fiftyBuyersCompeteForTheLastTicket() throws Exception {
        EventFixture event = createOnSaleEvent(1);
        List<TestHttpClient> buyers = buyers("rca", 50);

        List<Response> results = runConcurrently(buyers.stream()
                .map(buyer -> (Callable<Response>) () -> reserveUntilDefinitive(buyer, newKey(), event.firstType()))
                .toList());

        assertThat(results).filteredOn(r -> r.status() == 201).hasSize(1);
        assertThat(results).filteredOn(r -> r.status() == 409 && "SOLD_OUT".equals(r.stringField("code"))).hasSize(49);
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertThat(available(event.firstType())).isZero();
        assertReconciled(event.eventId());
    }

    @Test
    void c02_threeHundredIntentsForOneHundredTickets() throws Exception {
        EventFixture event = createOnSaleEvent(100);
        List<TestHttpClient> buyers = buyers("rcb", 100);

        // 100 位購票者同時起跑，每人依序送出 3 個不同的購買意圖（不同 key）
        List<List<Response>> perBuyer = runConcurrently(buyers.stream()
                .map(buyer -> (Callable<List<Response>>) () -> {
                    List<Response> mine = new ArrayList<>();
                    for (int i = 0; i < 3; i++) {
                        mine.add(reserveUntilDefinitive(buyer, newKey(), event.firstType()));
                    }
                    return mine;
                })
                .toList());
        List<Response> results = perBuyer.stream().flatMap(List::stream).toList();

        assertThat(results).hasSize(300);
        assertThat(results).filteredOn(r -> r.status() == 201).hasSize(100);
        assertThat(results).filteredOn(r -> r.status() == 409).hasSize(200);
        assertThat(ordersFor(event.firstType())).isEqualTo(100);
        assertThat(available(event.firstType())).isZero();
        assertReconciled(event.eventId());
    }

    @Test
    void c03_sameKeySentTwentyTimesAtOnceCreatesOneOrder() throws Exception {
        EventFixture event = createOnSaleEvent(10);
        TestHttpClient buyer = buyer("rcc");
        String key = newKey();

        List<Callable<Response>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> reserveUntilDefinitive(buyer, key, event.firstType()));
        }
        List<Response> results = runConcurrently(tasks);

        assertThat(results).filteredOn(r -> r.status() == 201).hasSize(1);
        assertThat(results).filteredOn(r -> r.status() == 200).hasSize(19);
        assertThat(results).extracting(r -> r.longField("orderId")).containsOnly(results.get(0).longField("orderId"));
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertThat(available(event.firstType())).isEqualTo(9);
        assertReconciled(event.eventId());
    }

    /**
     * 繞過節點上的閘門，直接在資料庫層讓同一把 key 同時進入預約交易
     * （對應兩個節點同時收到同一把 key 的情況）：只有一筆成功，其餘回滾、扣量撤銷。
     */
    @Test
    void sameKeyRaceAtDatabaseLevelKeepsOneOrderAndRestoresInventory() throws Exception {
        EventFixture event = createOnSaleEvent(10);
        buyer("rcd");
        long userId = jdbc.sql("SELECT id FROM app_user WHERE username = 'rcd0001'").query(Long.class).single();
        String key = newKey();
        String hash = ReservationService.payloadHash(event.firstType());

        List<Callable<TxOutcome>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> repository.reserve(userId, key, hash, event.firstType(), 1000, "TWD",
                    Duration.ofMinutes(10), "race-node"));
        }
        List<TxOutcome> outcomes = runConcurrently(tasks);

        assertThat(outcomes).filteredOn(o -> o instanceof TxOutcome.Held).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof TxOutcome.KeyTaken).hasSize(9);
        assertThat(ordersFor(event.firstType())).isEqualTo(1);
        assertThat(available(event.firstType())).isEqualTo(9);
        assertReconciled(event.eventId());
    }

    /** 讓所有工作在同一個起跑點同時開始。 */
    private static <T> List<T> runConcurrently(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
