package com.smg.events;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Live progress (PR-F036): SSE plus a REST fallback that serves the same outbox rows and a status snapshot. */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
class EventController {
  record Page(List<ProgressEvent> events, long next) {
  }

  private final EventStream stream;
  private final EventService events;

  EventController(EventStream stream, EventService events) {
    this.stream = stream;
    this.events = events;
  }

  /** Resumes after Last-Event-ID (a browser reconnect) or {@code after} (EventSource cannot set headers). */
  @GetMapping(value = "/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  SseEmitter stream(@RequestParam("runId") @Min(1) long runId,
      @RequestParam(name = "after", required = false) @Min(0) Long after,
      @RequestHeader(name = "Last-Event-ID", required = false) @Min(0) Long lastEventId, Authentication auth) {
    return stream.subscribe(auth.getName(), runId, lastEventId != null ? lastEventId : after);
  }

  /** {@code next} is the cursor for the following call: the last returned id, or {@code after} when nothing is new. */
  @GetMapping("/events")
  Page page(@RequestParam("runId") @Min(1) long runId, @RequestParam(name = "after", defaultValue = "0") @Min(0) long after,
      @RequestParam(name = "limit", defaultValue = "100") @Min(1) @Max(500) int limit) {
    List<ProgressEvent> page = events.after(runId, after, limit);
    return new Page(page, page.isEmpty() ? after : page.get(page.size() - 1).id());
  }

  @GetMapping("/runs/{runId}/status")
  EventService.RunStatus status(@PathVariable("runId") @Min(1) long runId) {
    return events.status(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found"));
  }
}
