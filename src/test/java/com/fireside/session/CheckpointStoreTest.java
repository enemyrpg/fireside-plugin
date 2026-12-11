package com.fireside.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fireside.event.UuidV7Generator;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Several clients (one store each) sharing one checkpoint folder, on one machine clock. */
public class CheckpointStoreTest
{
	private static final Instant T0 = Instant.parse("2026-12-11T19:00:00Z");
	private static final long ACCOUNT_A = 1111L;
	private static final long ACCOUNT_B = 2222L;

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final Gson gson = RuneLiteAPI.GSON;
	private final FakeClock clock = new FakeClock(T0);
	private final UuidV7Generator ids = new UuidV7Generator();

	private Path dir()
	{
		return folder.getRoot().toPath().resolve(CheckpointStore.DIR_NAME);
	}

	/** A client's store; each client (RuneLite process) has its own. */
	private CheckpointStore client()
	{
		return new CheckpointStore(Filepath.Unchecked.getRooted(dir()), gson, clock);
	}

	private SessionCheckpoint checkpoint(String sessionId, long account, Instant startedAt)
	{
		Instant now = clock.instant();
		long length = Duration.between(startedAt, now).getSeconds();
		return new SessionCheckpoint(sessionId, account, startedAt, now, length - length / 4, length / 4);
	}

	@Test
	public void twoLiveSessionsFromDifferentClientsAreNeverRecovered() throws IOException
	{
		CheckpointStore a = client();
		CheckpointStore b = client();
		String sessionA = ids.next();
		String sessionB = ids.next();
		for (int minute = 0; minute <= 30; minute++)
		{
			a.save(checkpoint(sessionA, ACCOUNT_A, T0));
			assertTrue(a.claimCrashed().isEmpty());
			b.save(checkpoint(sessionB, ACCOUNT_B, T0));
			assertTrue(b.claimCrashed().isEmpty());
			clock.advance(SessionTracker.CHECKPOINT_INTERVAL);
		}
		assertEquals(2, files().size());
	}

	@Test
	public void ownSessionIsNeverRecoveredEvenWhenStale() throws IOException
	{
		// E.g. the computer slept: this client wrote nothing for a while, but its session is still running.
		CheckpointStore a = client();
		a.save(checkpoint(ids.next(), ACCOUNT_A, T0));
		clock.advance(Duration.ofHours(2));
		assertTrue(a.claimCrashed().isEmpty());
		assertEquals(1, files().size());
	}

	@Test
	public void staleCheckpointIsRecoveredExactlyOnce() throws IOException
	{
		String crashed = ids.next();
		Instant start = T0.minus(Duration.ofMinutes(40));
		client().save(checkpoint(crashed, ACCOUNT_A, start));
		// That client is gone. Two other clients are running.
		CheckpointStore a = client();
		CheckpointStore b = client();
		clock.advance(CheckpointStore.STALE_AFTER.plusSeconds(1));

		List<CheckpointStore.Claimed> claimed = new ArrayList<>(a.claimCrashed());
		claimed.addAll(b.claimCrashed());
		assertEquals(1, claimed.size());
		SessionCheckpoint recovered = claimed.get(0).checkpoint();
		assertEquals(crashed, recovered.getSessionId());
		assertEquals(ACCOUNT_A, recovered.getAccountHash());
		assertEquals(start, recovered.getStartedAt());
		assertEquals(T0, recovered.getLastSeenAt());
		assertEquals(Duration.ofMinutes(40).getSeconds(), recovered.getActiveSeconds() + recovered.getAfkSeconds());

		a.finish(claimed.get(0));
		clock.advance(Duration.ofMinutes(10));
		assertTrue(a.claimCrashed().isEmpty());
		assertTrue(b.claimCrashed().isEmpty());
		assertTrue(client().claimCrashed().isEmpty());
		assertTrue(files().isEmpty());
	}

	@Test
	public void claimedButUnfinishedIsNotRecoveredAgain() throws IOException
	{
		client().save(checkpoint(ids.next(), ACCOUNT_A, T0));
		clock.advance(Duration.ofMinutes(5));
		CheckpointStore a = client();
		assertEquals(1, a.claimCrashed().size());
		// Not finished yet (the events are being queued): nobody else takes it.
		assertTrue(client().claimCrashed().isEmpty());
		assertTrue(a.claimCrashed().isEmpty());
	}

	@Test
	public void freshCheckpointBecomesRecoverableOnceStale() throws IOException
	{
		String sessionId = ids.next();
		client().save(checkpoint(sessionId, ACCOUNT_A, T0));
		CheckpointStore other = client();

		clock.advance(Duration.ofMinutes(2));
		assertTrue("Could still be a live client", other.claimCrashed().isEmpty());
		clock.advance(Duration.ofMinutes(1));
		assertTrue("Exactly at the limit: still live", other.claimCrashed().isEmpty());
		clock.advance(Duration.ofMillis(1));
		List<CheckpointStore.Claimed> claimed = other.claimCrashed();
		assertEquals(1, claimed.size());
		assertEquals(sessionId, claimed.get(0).checkpoint().getSessionId());
	}

	@Test
	public void cleanEndDeletesTheCheckpoint() throws IOException
	{
		CheckpointStore a = client();
		String ended = ids.next();
		String running = ids.next();
		a.save(checkpoint(ended, ACCOUNT_A, T0));
		a.save(checkpoint(running, ACCOUNT_B, T0));
		a.clear(ended);
		assertEquals(1, files().size());
		assertTrue(files().get(0).startsWith(running));
	}

	@Test
	public void sessionEndedInThisJvmIsNeverRecovered() throws IOException
	{
		// Plugin stop and start: the old executor writes a late checkpoint after the session ended.
		CheckpointStore store = client();
		String sessionId = ids.next();
		store.save(checkpoint(sessionId, ACCOUNT_A, T0));
		store.clear(sessionId);
		store.save(checkpoint(sessionId, ACCOUNT_A, T0));
		assertTrue("A late save is ignored", files().isEmpty());

		// Or the file was written by the old executor just before the clear ran.
		client().save(checkpoint(sessionId, ACCOUNT_A, T0));
		clock.advance(Duration.ofMinutes(10));
		assertTrue(store.claimCrashed().isEmpty());
		assertTrue("Deleted when found", files().isEmpty());
	}

	@Test
	public void unreadableCheckpointIsDeleted() throws IOException
	{
		Files.createDirectories(dir());
		Files.write(dir().resolve(ids.next() + CheckpointStore.SUFFIX), "{\"sessionId\":".getBytes(
			StandardCharsets.UTF_8));
		assertTrue(client().claimCrashed().isEmpty());
		assertTrue(files().isEmpty());
	}

	@Test
	public void abandonedClaimIsDeletedAfterADay() throws IOException
	{
		Files.createDirectories(dir());
		Path claim = dir().resolve(ids.next() + ".json.claimed-x");
		Files.write(claim, "{}".getBytes(StandardCharsets.UTF_8));
		Files.setLastModifiedTime(claim, FileTime.from(T0));
		clock.advance(Duration.ofHours(23));
		assertTrue(client().claimCrashed().isEmpty());
		assertEquals(1, files().size());
		clock.advance(Duration.ofHours(2));
		assertTrue(client().claimCrashed().isEmpty());
		assertTrue(files().isEmpty());
	}

	@Test
	public void noFolderNoCheckpoints() throws IOException
	{
		assertTrue(client().claimCrashed().isEmpty());
		assertFalse(Files.exists(dir()));
	}

	private List<String> files() throws IOException
	{
		if (!Files.isDirectory(dir()))
		{
			return new ArrayList<>();
		}
		try (Stream<Path> listing = Files.list(dir()))
		{
			return listing.map(p -> p.getFileName().toString()).collect(Collectors.toList());
		}
	}
}
