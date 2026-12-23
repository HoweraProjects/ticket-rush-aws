package demo.ticket.event;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.config.DemoProperties;
import demo.ticket.event.EventModels.CreateEventRequest;
import demo.ticket.event.EventModels.EventDetail;
import demo.ticket.event.EventModels.EventSnapshot;
import demo.ticket.event.EventModels.EventSummary;
import demo.ticket.event.EventModels.TicketTypeMeta;
import demo.ticket.event.EventModels.TicketTypeRequest;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 規格書第 3.2 節的讀取快取：活動列表 10 秒、活動詳情 1 秒、搶票用的票種資料 10 秒。
 * Caffeine 的 get(key, loader) 對同一個 key 只會有一個執行緒去查 DB，尖峰時不會同時打爆資料庫。
 */
@Service
public class EventService {

    private static final String ALL = "all";

    private final EventRepository events;
    private final Clock clock;
    private final Cache<String, List<EventSummary>> listCache;
    private final Cache<Long, EventSnapshot> detailCache;
    private final Cache<Long, TicketTypeMeta> metaCache;

    public EventService(EventRepository events, Clock clock, DemoProperties properties) {
        this.events = events;
        this.clock = clock;
        DemoProperties.Cache cache = properties.cache();
        this.listCache = Caffeine.newBuilder().expireAfterWrite(cache.eventListTtl()).maximumSize(1).build();
        this.detailCache = Caffeine.newBuilder().expireAfterWrite(cache.eventDetailTtl()).maximumSize(1_000).build();
        this.metaCache = Caffeine.newBuilder().expireAfterWrite(cache.ticketTypeTtl()).maximumSize(10_000).build();
    }

    @Transactional
    public long create(CreateEventRequest request) {
        if (!request.saleEndAt().isAfter(request.saleStartAt())) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "saleEndAt 必須晚於 saleStartAt");
        }
        Set<String> names = new HashSet<>();
        for (TicketTypeRequest type : request.ticketTypes()) {
            if (!names.add(type.name())) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "票種名稱重複：" + type.name());
            }
        }
        long eventId = events.insertEvent(request.name(), request.venue(), request.saleStartAt(), request.saleEndAt());
        for (TicketTypeRequest type : request.ticketTypes()) {
            events.insertTicketType(eventId, type.name(), type.price(), type.capacity());
        }
        listCache.invalidateAll();
        return eventId;
    }

    /** 結束販售。只清得到本節點的快取，其他節點最多晚一個 TTL 才看到。 */
    public void close(long eventId) {
        if (!events.close(eventId)) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        listCache.invalidateAll();
        detailCache.invalidate(eventId);
        metaCache.asMap().values().removeIf(meta -> meta.eventId() == eventId);
    }

    public List<EventSummary> list() {
        return listCache.get(ALL, key -> events.listPublished());
    }

    /** 管理頁用，不經快取。 */
    public List<EventSummary> listAllForAdmin() {
        return events.listAll(50);
    }

    public EventDetail detail(long eventId) {
        EventSnapshot snapshot = detailCache.get(eventId, id -> events.findEvent(id)
                .map(event -> new EventSnapshot(event, events.findTicketTypes(id)))
                .orElse(null));
        if (snapshot == null) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        return EventDetail.of(snapshot, clock.instant());
    }

    /** 搶票路徑用；查不到的票種不放進快取。 */
    public Optional<TicketTypeMeta> ticketTypeMeta(long ticketTypeId) {
        return Optional.ofNullable(metaCache.get(ticketTypeId, id -> events.findTicketTypeMeta(id).orElse(null)));
    }
}
