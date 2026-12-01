package com.smg.evidence;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Which fallback-produced observations the primary reassesses when it returns (DRD §7.3): uncertain (confidence below
 * the threshold), complex (the cited span is at least {@code minSpanLines} long) or high-impact (listed claim type).
 */
@ConfigurationProperties("smg.ai.reassess")
public record ReassessProperties(
    @DefaultValue("0.7") double confidenceBelow,
    @DefaultValue("40") int minSpanLines,
    @DefaultValue Set<String> claimTypes) {}
