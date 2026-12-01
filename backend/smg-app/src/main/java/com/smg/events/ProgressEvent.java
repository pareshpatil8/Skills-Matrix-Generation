package com.smg.events;

import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.OffsetDateTime;

/** One outbox row; {@code state} is the JSON object written with it, served unchanged by SSE and REST. */
public record ProgressEvent(long id, Long runId, String type, @JsonRawValue String state, OffsetDateTime createdAt) {
}
