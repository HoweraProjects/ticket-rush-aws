package demo.ticket.event;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 活動相關的請求、回應與快取用資料。 */
public final class EventModels {

    private EventModels() {
    }

    public enum EventStatus {
        PUBLISHED,
        CLOSED
    }

    public record EventSummary(long id, String name, String venue, Instant saleStartAt, Instant saleEndAt,
            EventStatus status) {
    }

    /** 快取的活動快照；serverTime 在回應時才補上，所以不放在這裡。 */
    record EventSnapshot(EventSummary event, List<TicketTypeView> ticketTypes) {
    }

    public record TicketTypeView(long id, String name, int price, String currency, int capacity,
            int availableApprox, boolean soldOut) {
    }

    public record EventDetail(long id, String name, String venue, Instant saleStartAt, Instant saleEndAt,
            EventStatus status, Instant serverTime, List<TicketTypeView> ticketTypes) {

        static EventDetail of(EventSnapshot snapshot, Instant serverTime) {
            EventSummary e = snapshot.event();
            return new EventDetail(e.id(), e.name(), e.venue(), e.saleStartAt(), e.saleEndAt(), e.status(),
                    serverTime, snapshot.ticketTypes());
        }
    }

    /** 搶票路徑需要的票種資料：發布後只有 status 可能變（CLOSED），其餘不變。 */
    public record TicketTypeMeta(long ticketTypeId, long eventId, int price, String currency,
            Instant saleStartAt, Instant saleEndAt, EventStatus eventStatus) {
    }

    public record CreateEventRequest(
            @NotBlank @Size(max = 100) String name,
            @Size(max = 100) String venue,
            @NotNull Instant saleStartAt,
            @NotNull Instant saleEndAt,
            @NotEmpty @Size(max = 20) List<@Valid @NotNull TicketTypeRequest> ticketTypes) {
    }

    public record TicketTypeRequest(
            @NotBlank @Size(max = 50) String name,
            @Min(0) @Max(10_000_000) int price,
            @Min(1) @Max(1_000_000) int capacity) {
    }
}
