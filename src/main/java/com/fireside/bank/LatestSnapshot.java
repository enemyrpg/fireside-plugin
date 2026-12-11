package com.fireside.bank;

import com.fireside.event.Event;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import lombok.Value;

/**
 * The latest snapshot of one kind (bank or potion storage) waiting to be
 * queued, per account.
 * <ul>
 * <li>The event is created when the snapshot is read (bank close): its time,
 * ID and session are the read's. Only the latest read is held; nothing is
 * queued at the read.</li>
 * <li>A snapshot whose hash equals the last <i>queued</i> one (stored per
 * account) is never sent.</li>
 * <li>{@link #queue} (logout, client close, plugin stop) queues the held
 * snapshot. {@link #onHop} queues it only if the account's last queued
 * snapshot of this kind is at least {@code hopInterval} old. The time is
 * stored per account next to the hash, so the limit holds across restarts.
 * A held snapshot that a hop did not queue waits for the next logout or
 * hop, even if its session has ended by then.</li>
 * </ul>
 * Not thread-safe: the tracker that owns it synchronizes.
 */
public final class LatestSnapshot
{
	@Value
	private static class Held
	{
		Event event;
		String hash;
		String profile;
	}

	private final String hashKey;
	private final String queuedAtKey;
	private final HashStore store;
	private final Duration hopInterval;
	private final Consumer<Event> sink;
	@Nullable
	private Held held;

	/**
	 * @param hashKey RS profile key of the last queued snapshot's hash
	 * @param queuedAtKey RS profile key of when it was queued (epoch millis)
	 */
	public LatestSnapshot(String hashKey, String queuedAtKey, HashStore store, Duration hopInterval,
		Consumer<Event> sink)
	{
		this.hashKey = hashKey;
		this.queuedAtKey = queuedAtKey;
		this.store = store;
		this.hopInterval = hopInterval;
		this.sink = sink;
	}

	/**
	 * A snapshot with {@code hash} was just read. {@code create} makes its
	 * event (null without an active session) and is only called if it is new.
	 */
	public void offer(String profile, String hash, Supplier<Event> create, Instant now)
	{
		if (held != null && !held.getProfile().equals(profile))
		{
			// Another account (should have been queued at logout): its last state goes first.
			submit(now);
		}
		if (held != null && held.getHash().equals(hash))
		{
			return;
		}
		if (hash.equals(store.get(profile, hashKey)))
		{
			// Back to what was last queued: nothing to send, and the held change is outdated.
			held = null;
			return;
		}
		Event event = create.get();
		if (event != null)
		{
			held = new Held(event, hash, profile);
		}
	}

	/** Logout, client close or plugin stop: queues the held snapshot. */
	public void queue(Instant now)
	{
		if (held != null)
		{
			submit(now);
		}
	}

	/** World hop: queues the held snapshot if the account's last one is at least the hop interval old. */
	public void onHop(Instant now)
	{
		if (held != null && hopAllowed(held.getProfile(), now))
		{
			submit(now);
		}
	}

	/** Forgets the held snapshot (sending turned off). */
	public void drop()
	{
		held = null;
	}

	/**
	 * The server cannot take these snapshots: forgets the held one and every
	 * account's stored hash and time, so the next read after an upgrade is
	 * sent again (also a snapshot the server rejected).
	 */
	public void forget()
	{
		held = null;
		store.clearAll(hashKey);
		store.clearAll(queuedAtKey);
	}

	public boolean hasHeld()
	{
		return held != null;
	}

	private boolean hopAllowed(String profile, Instant now)
	{
		Instant last = parse(store.get(profile, queuedAtKey));
		// A time in the future means the clock moved back: never let it block the bank for good.
		return last == null || last.isAfter(now) || !now.isBefore(last.plus(hopInterval));
	}

	@Nullable
	private static Instant parse(@Nullable String value)
	{
		if (value == null)
		{
			return null;
		}
		try
		{
			return Instant.ofEpochMilli(Long.parseLong(value));
		}
		catch (NumberFormatException e)
		{
			return null;
		}
	}

	private void submit(Instant now)
	{
		Held submitted = held;
		held = null;
		sink.accept(submitted.getEvent());
		store.set(submitted.getProfile(), hashKey, submitted.getHash());
		store.set(submitted.getProfile(), queuedAtKey, String.valueOf(now.toEpochMilli()));
	}
}
