package pl.codelobby.auth.dto;

import java.time.Instant;

/** One device the person is signed in on; device is null when it is not known. */
public record SessionResponse(Long id, String device, Instant createdAt, Instant lastUsedAt, boolean current) {
}
