package demo.ticket.event;

import java.util.List;

import demo.ticket.event.EventModels.CreateEventRequest;
import demo.ticket.event.EventModels.EventDetail;
import demo.ticket.event.EventModels.EventSummary;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節的活動 API。活動發布後不提供任何修改票種、價格、容量的端點。 */
@RestController
public class EventController {

    private final EventService events;

    public EventController(EventService events) {
        this.events = events;
    }

    @GetMapping("/api/events")
    List<EventSummary> list() {
        return events.list();
    }

    @GetMapping("/api/events/{id}")
    EventDetail detail(@PathVariable long id) {
        return events.detail(id);
    }

    @GetMapping("/api/admin/events")
    List<EventSummary> listForAdmin() {
        return events.listAllForAdmin();
    }

    @PostMapping("/api/admin/events")
    ResponseEntity<EventDetail> create(@Valid @RequestBody CreateEventRequest request) {
        long id = events.create(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(events.detail(id));
    }

    @PostMapping("/api/admin/events/{id}/close")
    EventDetail close(@PathVariable long id) {
        events.close(id);
        return events.detail(id);
    }
}
