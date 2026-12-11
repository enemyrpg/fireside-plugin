package com.fireside.session;

import com.fireside.event.SessionSummary;
import java.time.Instant;
import lombok.NonNull;
import lombok.Value;

/**
 * What a crash would lose: a running session's totals as of
 * {@link #lastSeenAt}, the last time the client was known to be running.
 * Kept in a local file only, never sent as is. {@code activeSeconds +
 * afkSeconds} is the length from {@link #startedAt} to {@link #lastSeenAt}.
 */
@Value
public class SessionCheckpoint
{
	@NonNull
	String sessionId;
	/** For the envelope of the recovered events. */
	long accountHash;
	@NonNull
	Instant startedAt;
	@NonNull
	Instant lastSeenAt;
	long activeSeconds;
	long afkSeconds;

	static SessionCheckpoint of(String sessionId, long accountHash, SessionSummary totals)
	{
		return new SessionCheckpoint(sessionId, accountHash, totals.getStartedAt(), totals.getEndedAt(),
			totals.getActiveSeconds(), totals.getAfkSeconds());
	}

	/** The {@code session.summary} of a crashed session, ending at {@link #lastSeenAt}. */
	public SessionSummary recoveredSummary()
	{
		return new SessionSummary(startedAt, lastSeenAt, activeSeconds, afkSeconds, true);
	}
}
