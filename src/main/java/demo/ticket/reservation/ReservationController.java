package demo.ticket.reservation;

import java.time.Instant;
import java.util.regex.Pattern;

import demo.ticket.common.AccessLogFilter;
import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.reservation.ReservationService.Reservation;
import demo.ticket.user.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.2 節：POST /api/reservations。新取得保留回 201，同 key 回播回 200。 */
@RestController
public class ReservationController {

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9_-]{16,64}");

    private final ReservationService reservations;

    public ReservationController(ReservationService reservations) {
        this.reservations = reservations;
    }

    @PostMapping("/api/reservations")
    ResponseEntity<ReservationResponse> reserve(
            @AuthenticationPrincipal CurrentUser user,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody ReservationRequest body,
            HttpServletRequest request) {
        if (key == null || !KEY_PATTERN.matcher(key).matches()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Idempotency-Key 必須是 16～64 個英數字、底線或連字號");
        }
        Reservation reservation = reservations.reserve(user.id(), key, body.ticketTypeId());
        AccessLogFilter.recordResult(request, reservation.replayed() ? "REPLAY" : "HELD", null);
        return ResponseEntity.status(reservation.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(ReservationResponse.of(reservation));
    }

    record ReservationRequest(@NotNull @Positive Long ticketTypeId) {
    }

    record ReservationResponse(String result, long orderId, Instant expiresAt, String orderStatus, boolean replayed) {
        static ReservationResponse of(Reservation r) {
            return new ReservationResponse("HELD", r.orderId(), r.expiresAt(), r.orderStatus(), r.replayed());
        }
    }
}
