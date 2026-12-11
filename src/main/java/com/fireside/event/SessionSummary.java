package com.fireside.event;

import java.time.Duration;
import java.time.Instant;
import lombok.NonNull;
import lombok.Value;

/**
 * {@code session.summary}: a session's totals, sent just before
 * {@code session.end}. {@code activeSeconds + afkSeconds} is always the
 * session's length in whole seconds. {@code recovered} is true when it was
 * rebuilt after a crash from the local checkpoint.
 */
@Value
public class SessionSummary implements EventPayload
{
	@NonNull
	Instant startedAt;
	@NonNull
	Instant endedAt;
	long activeSeconds;
	long afkSeconds;
	boolean recovered;

	/**
	 * Totals from the session's start, end and AFK time. The length and the
	 * AFK time are rounded to whole seconds, the AFK time is capped at the
	 * length, and the active time is the rest.
	 */
	public static SessionSummary of(Instant startedAt, Instant endedAt, Duration afk, boolean recovered)
	{
		if (endedAt.isBefore(startedAt))
		{
			throw new IllegalArgumentException("endedAt is before startedAt");
		}
		long total = roundSeconds(Duration.between(startedAt, endedAt));
		long afkSeconds = Math.min(total, roundSeconds(afk.isNegative() ? Duration.ZERO : afk));
		return new SessionSummary(startedAt, endedAt, total - afkSeconds, afkSeconds, recovered);
	}

	private static long roundSeconds(Duration duration)
	{
		return (duration.toMillis() + 500) / 1000;
	}

	@Override
	public EventType type()
	{
		return EventType.SESSION_SUMMARY;
	}
}
