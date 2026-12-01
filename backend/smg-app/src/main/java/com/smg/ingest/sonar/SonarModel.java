package com.smg.ingest.sonar;

import java.time.OffsetDateTime;
import java.util.List;

/** Values shared by the collector, the store and the API. */
final class SonarModel {
  private SonarModel() {}

  /** One negotiated capability. {@code status} is AVAILABLE or UNAVAILABLE; an unavailable one says why. */
  record Capability(String capability, String status, String reason) {}

  record Snapshot(String version, String edition, List<Capability> capabilities) {}

  /** One source object revision candidate; the fingerprint is derived from the payload by the store. */
  record Item(String type, String externalId, String payload, OffsetDateTime eventTime) {}

  /** Outcome for one evidence kind. {@code cursor} is the new issue watermark, null when it must not advance. */
  record Evidence(String name, String status, String note, List<Item> items, String cursor) {}

  record Coverage(String evidence, String status, String note, int objectCount, OffsetDateTime collectedAt) {}
}
