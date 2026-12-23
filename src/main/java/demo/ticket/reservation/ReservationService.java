package demo.ticket.reservation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.common.FaultInjector;
import demo.ticket.common.FaultInjector.Point;
import demo.ticket.config.DemoProperties;
import demo.ticket.config.NodeInfo;
import demo.ticket.event.EventModels.EventStatus;
import demo.ticket.event.EventModels.TicketTypeMeta;
import demo.ticket.event.EventService;
import demo.ticket.reservation.ReservationRepository.ExistingOrder;
import demo.ticket.reservation.ReservationRepository.TxOutcome;
import demo.ticket.reservation.ReservationStats.Outcome;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

/**
 * 規格書第 3.1 節：搶票請求依序通過 ①～⑧ 關卡，越便宜的檢查越早做。
 * 正確性只靠第 ⑧ 步的條件扣量；前面幾層只會「提早拒絕」，不會「提早答應」。
 */
@Service
public class ReservationService {

    private final EventService events;
    private final ReservationRepository repository;
    private final AdmissionGate admission;
    private final UserInFlightGuard inFlight;
    private final SoldOutCache soldOut;
    private final ReservationStats stats;
    private final FaultInjector faults;
    private final NodeInfo nodeInfo;
    private final Clock clock;
    private final DemoProperties properties;

    public ReservationService(EventService events, ReservationRepository repository, AdmissionGate admission,
            UserInFlightGuard inFlight, SoldOutCache soldOut, ReservationStats stats, FaultInjector faults,
            NodeInfo nodeInfo, Clock clock, DemoProperties properties) {
        this.events = events;
        this.repository = repository;
        this.admission = admission;
        this.inFlight = inFlight;
        this.soldOut = soldOut;
        this.stats = stats;
        this.faults = faults;
        this.nodeInfo = nodeInfo;
        this.clock = clock;
        this.properties = properties;
    }

    public record Reservation(long orderId, Instant expiresAt, String orderStatus, boolean replayed) {
    }

    public Reservation reserve(long userId, String requestKey, long ticketTypeId) {
        TicketTypeMeta meta = events.ticketTypeMeta(ticketTypeId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "找不到票種"));
        String payloadHash = payloadHash(ticketTypeId);

        // ② 尚未開賣：開賣前不可能有任何保留，所以可以在查 key 之前直接拒絕
        if (clock.instant().isBefore(meta.saleStartAt())) {
            throw reject(Outcome.NOT_ON_SALE, ApiException.withReason(ErrorCode.NOT_ON_SALE, "NOT_STARTED"));
        }

        // ③ 同一使用者在本節點已有進行中的請求
        if (!inFlight.tryEnter(userId)) {
            throw reject(Outcome.BUSY_USER_IN_FLIGHT, busy("USER_IN_FLIGHT", HttpStatus.TOO_MANY_REQUESTS));
        }
        try {
            // ④ 預約許可
            if (!admission.tryAcquire()) {
                throw reject(Outcome.BUSY_ADMISSION, busy("ADMISSION", HttpStatus.TOO_MANY_REQUESTS));
            }
            try {
                return reserveWithPermit(userId, requestKey, payloadHash, meta);
            } catch (TransientDataAccessException | DataAccessResourceFailureException | TransactionException e) {
                // 鎖逾時、敘述逾時、死鎖、取不到連線、提交結果不明：客戶端用原 key 重試
                throw reject(Outcome.BUSY_DB, busy("DB_TIMEOUT", HttpStatus.SERVICE_UNAVAILABLE));
            } catch (ApiException e) {
                throw e;
            } catch (RuntimeException e) {
                stats.record(Outcome.ERROR);
                throw e;
            } finally {
                admission.release();
            }
        } finally {
            inFlight.release(userId);
        }
    }

    private Reservation reserveWithPermit(long userId, String requestKey, String payloadHash, TicketTypeMeta meta) {
        // ⑤ 同一把 key 已有訂單：回播（或 KEY_CONFLICT）
        Optional<Reservation> replay = replayIfExists(userId, requestKey, payloadHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        // ⑥ 販售已結束
        if (meta.eventStatus() == EventStatus.CLOSED || !clock.instant().isBefore(meta.saleEndAt())) {
            throw reject(Outcome.NOT_ON_SALE, ApiException.withReason(ErrorCode.NOT_ON_SALE, "ENDED"));
        }

        // ⑦ 本節點的售完快取
        if (soldOut.isSoldOut(meta.ticketTypeId())) {
            throw reject(Outcome.SOLD_OUT_CACHE, new ApiException(ErrorCode.SOLD_OUT));
        }

        // ⑧ 預約交易
        TxOutcome outcome = repository.reserve(userId, requestKey, payloadHash, meta.ticketTypeId(),
                meta.price(), meta.currency(), properties.holdDuration(), nodeInfo.nodeId());
        return switch (outcome) {
            case TxOutcome.Held held -> {
                if (held.remaining() == 0) {
                    soldOut.markSoldOut(meta.ticketTypeId());
                }
                faults.hit(Point.RESERVATION_AFTER_COMMIT);
                stats.record(Outcome.HELD);
                yield new Reservation(held.orderId(), held.expiresAt(), "HELD", false);
            }
            case TxOutcome.SoldOut ignored -> {
                soldOut.markSoldOut(meta.ticketTypeId());
                // 同一把 key 的另一個請求可能剛好拿走最後一張：先查一次，避免誤報已售完
                yield replayIfExists(userId, requestKey, payloadHash)
                        .orElseThrow(() -> reject(Outcome.SOLD_OUT_DB, new ApiException(ErrorCode.SOLD_OUT)));
            }
            case TxOutcome.KeyTaken ignored -> replayIfExists(userId, requestKey, payloadHash)
                    .orElseThrow(() -> reject(Outcome.BUSY_DB, busy("DB_TIMEOUT", HttpStatus.SERVICE_UNAVAILABLE)));
        };
    }

    private Optional<Reservation> replayIfExists(long userId, String requestKey, String payloadHash) {
        Optional<ExistingOrder> existing = repository.findByKey(userId, requestKey);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        ExistingOrder order = existing.get();
        if (!order.payloadHash().equals(payloadHash)) {
            throw reject(Outcome.KEY_CONFLICT, new ApiException(ErrorCode.KEY_CONFLICT));
        }
        stats.record(Outcome.REPLAY);
        return Optional.of(new Reservation(order.id(), order.expiresAt(), order.status(), true));
    }

    private ApiException busy(String reason, HttpStatus status) {
        return ApiException.busy(reason, status, properties.admission().retryAfterSeconds());
    }

    private ApiException reject(Outcome outcome, ApiException exception) {
        stats.record(outcome);
        return exception;
    }

    static String payloadHash(long ticketTypeId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("ticketTypeId=" + ticketTypeId + ";quantity=1").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
