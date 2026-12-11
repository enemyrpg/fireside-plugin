package com.fireside.session;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Crash checkpoints on disk: one file per running session,
 * {@code <sessionId>.json}, in the plugin's checkpoint folder. Several
 * clients (one per account) share the folder, so:
 * <ul>
 * <li>A checkpoint counts as crashed only when its {@code lastSeenAt} is more
 * than {@link #STALE_AFTER} old; a live client rewrites its file every
 * minute.</li>
 * <li>Sessions this client started are never recovered by it; files of
 * sessions that ended cleanly in this JVM are deleted when found.</li>
 * <li>A stale file is claimed by an atomic rename before it is read, so only
 * one client recovers it, and only once.</li>
 * </ul>
 * Kept for the plugin's lifetime (across stop and start), so a file the old
 * executor has not deleted yet is still known to be ended. All methods are
 * synchronized and do disk IO: call them on the plugin's executor only.
 */
@Slf4j
public class CheckpointStore
{
	/** A live client rewrites its checkpoint every {@link SessionTracker#CHECKPOINT_INTERVAL}. */
	public static final Duration STALE_AFTER = Duration.ofMinutes(3);
	/** The folder in the plugin's data folder. */
	public static final String DIR_NAME = "session-checkpoints";
	/** A claimed file left by a crash during recovery is deleted after this long (never recovered twice). */
	static final Duration ABANDONED_CLAIM_AFTER = Duration.ofDays(1);
	static final String SUFFIX = ".json";
	private static final String TEMP_SUFFIX = ".json.tmp";
	private static final String CLAIM_SUFFIX = ".claimed-";

	private final Filepath dir;
	private final Gson gson;
	private final Clock clock;
	/** Names this client's claimed files, so two clients never use the same name. */
	private final String clientToken = UUID.randomUUID().toString();
	/** Sessions this client has saved: never recovered by it. */
	private final Set<String> mine = new HashSet<>();
	/** Sessions that ended cleanly in this JVM: their files are deleted when found. */
	private final Set<String> ended = new HashSet<>();

	public CheckpointStore(Filepath dir, Gson gson, Clock clock)
	{
		this.dir = dir;
		this.gson = gson;
		this.clock = clock;
	}

	/** Writes a running session's checkpoint (temp file, then an atomic move). */
	public synchronized void save(SessionCheckpoint checkpoint) throws IOException
	{
		String sessionId = checkpoint.getSessionId();
		if (ended.contains(sessionId))
		{
			// Written late by an old executor after the session ended.
			return;
		}
		mine.add(sessionId);
		dir.createDirectories();
		Filepath temp = dir.joinSegment(sessionId + TEMP_SUFFIX);
		temp.write(gson.toJson(Stored.of(checkpoint)).getBytes(StandardCharsets.UTF_8));
		Filepath target = file(sessionId);
		try
		{
			temp.moveTo(target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		}
		catch (AtomicMoveNotSupportedException e)
		{
			temp.moveTo(target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/** The session ended cleanly: deletes its checkpoint, now and whenever it turns up later. */
	public synchronized void clear(String sessionId) throws IOException
	{
		ended.add(sessionId);
		file(sessionId).deleteIfExists();
		dir.joinSegment(sessionId + TEMP_SUFFIX).deleteIfExists();
	}

	/**
	 * Claims every crashed checkpoint: stale, not this client's, not ended
	 * in this JVM. The caller queues the recovered events and then calls
	 * {@link #finish} for each.
	 */
	public synchronized List<Claimed> claimCrashed() throws IOException
	{
		if (!dir.isDirectory())
		{
			return new ArrayList<>();
		}
		Instant now = clock.instant();
		List<Filepath> files;
		try (Stream<Filepath> listing = dir.walk(1))
		{
			files = listing.filter(Filepath::isFile).collect(Collectors.toList());
		}
		List<Claimed> claimed = new ArrayList<>();
		for (Filepath file : files)
		{
			String name = file.getFileName();
			if (name.contains(CLAIM_SUFFIX))
			{
				deleteIfAbandoned(file, now);
				continue;
			}
			if (!name.endsWith(SUFFIX))
			{
				continue;
			}
			String sessionId = name.substring(0, name.length() - SUFFIX.length());
			if (ended.contains(sessionId))
			{
				file.deleteIfExists();
				continue;
			}
			if (mine.contains(sessionId))
			{
				continue;
			}
			SessionCheckpoint checkpoint = read(file);
			if (checkpoint == null)
			{
				log.debug("Deleting an unreadable session checkpoint");
				file.deleteIfExists();
				continue;
			}
			if (Duration.between(checkpoint.getLastSeenAt(), now).compareTo(STALE_AFTER) <= 0)
			{
				// Another client's live session.
				continue;
			}
			Filepath claim = dir.joinSegment(name + CLAIM_SUFFIX + clientToken);
			try
			{
				file.moveTo(claim, StandardCopyOption.ATOMIC_MOVE);
			}
			catch (NoSuchFileException e)
			{
				// Claimed by another client.
				continue;
			}
			// Read again: the file may have been rewritten between the first read and the claim.
			SessionCheckpoint claimedCheckpoint = read(claim);
			if (claimedCheckpoint == null)
			{
				claim.deleteIfExists();
				continue;
			}
			claimed.add(new Claimed(claimedCheckpoint, claim));
		}
		return claimed;
	}

	/** The recovered events are queued: deletes the claimed file. */
	public synchronized void finish(Claimed claimed) throws IOException
	{
		ended.add(claimed.checkpoint.getSessionId());
		claimed.file.deleteIfExists();
	}

	private Filepath file(String sessionId)
	{
		return dir.joinSegment(sessionId + SUFFIX);
	}

	@Nullable
	private SessionCheckpoint read(Filepath file)
	{
		try (Reader reader = file.openReader())
		{
			Stored stored = gson.fromJson(reader, Stored.class);
			return stored == null ? null : stored.toCheckpoint();
		}
		catch (IOException | JsonParseException | IllegalArgumentException | NullPointerException e)
		{
			return null;
		}
	}

	private static void deleteIfAbandoned(Filepath file, Instant now) throws IOException
	{
		Instant modified = file.getLastModifiedTime().toInstant();
		if (Duration.between(modified, now).compareTo(ABANDONED_CLAIM_AFTER) > 0)
		{
			file.deleteIfExists();
		}
	}

	/** A crashed checkpoint this client has claimed. */
	public static final class Claimed
	{
		private final SessionCheckpoint checkpoint;
		private final Filepath file;

		Claimed(SessionCheckpoint checkpoint, Filepath file)
		{
			this.checkpoint = checkpoint;
			this.file = file;
		}

		public SessionCheckpoint checkpoint()
		{
			return checkpoint;
		}
	}

	/** The file format: plain fields, times as epoch milliseconds. */
	private static final class Stored
	{
		String sessionId;
		long accountHash;
		long startedAt;
		long lastSeenAt;
		long activeSeconds;
		long afkSeconds;

		static Stored of(SessionCheckpoint checkpoint)
		{
			Stored stored = new Stored();
			stored.sessionId = checkpoint.getSessionId();
			stored.accountHash = checkpoint.getAccountHash();
			stored.startedAt = checkpoint.getStartedAt().toEpochMilli();
			stored.lastSeenAt = checkpoint.getLastSeenAt().toEpochMilli();
			stored.activeSeconds = checkpoint.getActiveSeconds();
			stored.afkSeconds = checkpoint.getAfkSeconds();
			return stored;
		}

		SessionCheckpoint toCheckpoint()
		{
			if (activeSeconds < 0 || afkSeconds < 0 || lastSeenAt < startedAt)
			{
				throw new IllegalArgumentException("invalid checkpoint");
			}
			return new SessionCheckpoint(sessionId, accountHash, Instant.ofEpochMilli(startedAt),
				Instant.ofEpochMilli(lastSeenAt), activeSeconds, afkSeconds);
		}
	}
}
