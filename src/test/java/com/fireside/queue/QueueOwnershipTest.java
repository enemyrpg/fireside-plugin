package com.fireside.queue;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.fireside.event.Event;
import com.fireside.event.EventJson;
import com.fireside.event.SessionEnd;
import com.fireside.event.UuidV7Generator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Several clients on one queue folder: each has its own queue, and a queue
 * whose client is gone is adopted by exactly one other client, each event once.
 * Two open queues in this JVM are two live clients (their locks are held).
 */
public class QueueOwnershipTest
{
	private static final Instant NOW = Instant.parse("2026-11-13T18:00:00.123Z");

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final Gson gson = RuneLiteAPI.GSON;
	private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
	private final EventJson json = new EventJson(gson);
	private final UuidV7Generator ids = new UuidV7Generator();
	private final List<EventQueue> opened = Collections.synchronizedList(new ArrayList<>());

	@After
	public void closeQueues()
	{
		new ArrayList<>(opened).forEach(EventQueue::close);
	}

	private Path root()
	{
		return folder.getRoot().toPath().resolve("queue");
	}

	private Path clients()
	{
		return root().resolve(EventQueue.CLIENTS_DIR);
	}

	private EventQueue newQueue(Path root)
	{
		EventQueue queue = new EventQueue(Filepath.Unchecked.getRooted(root), gson, clock);
		opened.add(queue);
		return queue;
	}

	private EventQueue openQueue() throws IOException
	{
		EventQueue queue = newQueue(root());
		queue.open();
		return queue;
	}

	private List<String> lines(int count)
	{
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < count; i++)
		{
			lines.add(json.toJson(new Event(ids.next(), 42L, NOW, "01933c40-1111-7aaa-bbbb-ccccdddd0001",
				new SessionEnd(SessionEnd.Reason.LOGOUT))));
		}
		return lines;
	}

	private static Set<String> idsOf(List<String> lines)
	{
		return lines.stream().map(EventQueue::eventIdOf).collect(Collectors.toSet());
	}

	private static List<String> queuedIds(EventQueue queue) throws IOException
	{
		return queue.head(Integer.MAX_VALUE, Long.MAX_VALUE).stream().map(QueuedEvent::getEventId)
			.collect(Collectors.toList());
	}

	private static String tokenOf(EventQueue queue)
	{
		return Filepath.Unchecked.getPath(queue.pendingFile()).getParent().getFileName().toString();
	}

	/** A queue folder left behind by a client that is gone, as a crash leaves it. */
	private static Path writeQueueFolder(Path clients, String name, List<String> lines) throws IOException
	{
		Path dir = clients.resolve(name);
		Files.createDirectories(dir);
		StringBuilder sb = new StringBuilder();
		lines.forEach(l -> sb.append(l).append('\n'));
		Files.write(dir.resolve(EventQueue.PENDING_FILE), sb.toString().getBytes(StandardCharsets.UTF_8));
		return dir;
	}

	private List<String> entries(Path dir) throws IOException
	{
		if (!Files.isDirectory(dir))
		{
			return Collections.emptyList();
		}
		try (Stream<Path> list = Files.list(dir))
		{
			return list.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
		}
	}

	@Test
	public void twoRunningClientsKeepTheirOwnQueues() throws Exception
	{
		EventQueue a = openQueue();
		EventQueue b = openQueue();
		List<String> linesA = lines(2);
		List<String> linesB = lines(3);
		a.append(linesA);
		b.append(linesB);

		assertNotEquals(a.pendingFile(), b.pendingFile());
		assertEquals(0, a.adoptLeftovers());
		assertEquals(0, b.adoptLeftovers());
		assertEquals(idsOf(linesA), new HashSet<>(queuedIds(a)));
		assertEquals(idsOf(linesB), new HashSet<>(queuedIds(b)));

		// A new client does not take a running client's queue either.
		EventQueue c = openQueue();
		assertEquals(0, c.size());
		assertEquals(2, a.size());
		assertEquals(3, b.size());
	}

	@Test
	public void queueOfACrashedClientIsAdoptedAtStart() throws Exception
	{
		String crashed = UUID.randomUUID().toString();
		List<String> lines = lines(4);
		writeQueueFolder(clients(), crashed, lines);
		// Its lock file is still there, but nobody holds the lock any more.
		Files.write(clients().resolve(crashed + ClientLock.LOCK_SUFFIX), new byte[0]);

		EventQueue queue = openQueue();
		assertEquals(4, queue.size());
		assertEquals(lines.stream().map(EventQueue::eventIdOf).collect(Collectors.toList()), queuedIds(queue));
		assertFalse(Files.exists(clients().resolve(crashed)));
		assertFalse(Files.exists(clients().resolve(crashed + ClientLock.LOCK_SUFFIX)));
	}

	@Test
	public void queueWithoutALockFileIsAdopted() throws Exception
	{
		String gone = UUID.randomUUID().toString();
		writeQueueFolder(clients(), gone, lines(2));
		assertEquals(2, openQueue().size());
		assertFalse(Files.exists(clients().resolve(gone)));
	}

	@Test
	public void clientsStartingTogetherAdoptALeftoverOnce() throws Exception
	{
		ExecutorService threads = Executors.newFixedThreadPool(2);
		try
		{
			for (int round = 0; round < 40; round++)
			{
				Path root = folder.getRoot().toPath().resolve("race-" + round);
				List<String> lines = lines(5);
				writeQueueFolder(root.resolve(EventQueue.CLIENTS_DIR), UUID.randomUUID().toString(), lines);
				CyclicBarrier start = new CyclicBarrier(2);
				List<Future<EventQueue>> both = new ArrayList<>();
				for (int i = 0; i < 2; i++)
				{
					both.add(threads.submit(() ->
					{
						EventQueue queue = newQueue(root);
						start.await();
						queue.open();
						return queue;
					}));
				}
				List<String> all = new ArrayList<>();
				for (Future<EventQueue> f : both)
				{
					all.addAll(queuedIds(f.get(10, TimeUnit.SECONDS)));
				}
				Collections.sort(all);
				List<String> expected = new ArrayList<>(idsOf(lines));
				Collections.sort(expected);
				assertEquals("round " + round, expected, all);
			}
		}
		finally
		{
			threads.shutdownNow();
		}
	}

	@Test
	public void cleanCloseOfAnEmptyQueueLeavesNothing() throws Exception
	{
		EventQueue queue = openQueue();
		assertEquals(2, entries(clients()).size());
		queue.close();
		assertEquals(Collections.emptyList(), entries(clients()));
	}

	@Test
	public void queueOfAClosedClientIsSentByTheOneStillPlaying() throws Exception
	{
		EventQueue playing = openQueue();
		playing.append(lines(1));
		EventQueue closing = openQueue();
		List<String> left = lines(3);
		closing.append(left);
		String token = tokenOf(closing);
		closing.close();

		// The folder stays for another client; the lock is gone.
		assertTrue(Files.exists(clients().resolve(token).resolve(EventQueue.PENDING_FILE)));
		assertFalse(Files.exists(clients().resolve(token + ClientLock.LOCK_SUFFIX)));

		assertEquals(3, playing.adoptLeftovers());
		assertEquals(4, playing.size());
		assertTrue(queuedIds(playing).containsAll(idsOf(left)));
		assertFalse(Files.exists(clients().resolve(token)));
		assertEquals(0, playing.adoptLeftovers());
	}

	@Test
	public void restartInTheSameJvmAdoptsTheOldQueueOnlyAfterItCloses() throws Exception
	{
		EventQueue old = openQueue();
		old.append(lines(2));
		// The new plugin instance starts while the old one is still closing.
		EventQueue fresh = openQueue();
		assertEquals(0, fresh.size());
		assertEquals(2, old.size());

		old.close();
		assertEquals(2, fresh.adoptLeftovers());
	}

	@Test
	public void crashWhileAdoptingLosesAndDuplicatesNothing() throws Exception
	{
		// Client B claimed X, appended X's events to its own queue, and crashed before deleting X.
		String b = UUID.randomUUID().toString();
		String x = UUID.randomUUID().toString();
		List<String> own = lines(2);
		List<String> fromX = lines(3);
		List<String> merged = new ArrayList<>(own);
		merged.addAll(fromX);
		writeQueueFolder(clients(), b, merged);
		writeQueueFolder(clients(), x + Leftovers.CLAIM_INFIX + b, fromX);
		Files.write(clients().resolve(x + ClientLock.LOCK_SUFFIX), new byte[0]);

		EventQueue queue = openQueue();
		List<String> queued = queuedIds(queue);
		assertEquals(5, queued.size());
		assertEquals(idsOf(merged), new HashSet<>(queued));
		assertEquals(5, queue.size());
		assertEquals(Collections.singletonList(tokenOf(queue)), entries(clients()).stream()
			.filter(n -> !n.endsWith(ClientLock.LOCK_SUFFIX)).collect(Collectors.toList()));
		assertFalse(Files.exists(clients().resolve(x + ClientLock.LOCK_SUFFIX)));
	}

	@Test
	public void folderClaimedByARunningClientIsLeftToIt() throws Exception
	{
		EventQueue claimer = openQueue();
		// Its own claim, not deleted yet (e.g. the delete failed).
		List<String> lines = lines(2);
		writeQueueFolder(clients(), UUID.randomUUID() + Leftovers.CLAIM_INFIX + tokenOf(claimer), lines);

		EventQueue other = openQueue();
		assertEquals(0, other.size());

		assertEquals(2, claimer.adoptLeftovers());
		assertEquals(idsOf(lines), new HashSet<>(queuedIds(claimer)));
	}

	@Test
	public void sharedQueueFromAnOlderVersionIsAdoptedOnce() throws Exception
	{
		Files.createDirectories(root());
		List<String> lines = lines(3);
		StringBuilder sb = new StringBuilder();
		lines.forEach(l -> sb.append(l).append('\n'));
		Files.write(root().resolve(EventQueue.PENDING_FILE), sb.toString().getBytes(StandardCharsets.UTF_8));

		EventQueue a = openQueue();
		EventQueue b = openQueue();
		assertEquals(3, a.size());
		assertEquals(0, b.size());
		assertFalse(Files.exists(root().resolve(EventQueue.PENDING_FILE)));
		assertEquals(idsOf(lines), new HashSet<>(queuedIds(a)));
	}

	@Test
	public void unreadableLineInAnAdoptedQueueGoesToTheErrorLog() throws Exception
	{
		List<String> lines = lines(2);
		List<String> withBroken = new ArrayList<>(lines);
		withBroken.add(lines(1).get(0).substring(0, 30));
		writeQueueFolder(clients(), UUID.randomUUID().toString(), withBroken);

		EventQueue queue = openQueue();
		assertEquals(2, queue.size());
		assertEquals(1, queue.rejectedCount());
		List<String> log = Files.readAllLines(root().resolve(EventQueue.REJECTED_FILE), StandardCharsets.UTF_8);
		JsonObject entry = new JsonParser().parse(log.get(0)).getAsJsonObject();
		assertEquals(withBroken.get(2), entry.get("line").getAsString());
	}

	@Test
	public void oldLockFilesWithoutAFolderAreDeleted() throws Exception
	{
		Files.createDirectories(clients());
		Path old = clients().resolve(UUID.randomUUID() + ClientLock.LOCK_SUFFIX);
		Path young = clients().resolve(UUID.randomUUID() + ClientLock.LOCK_SUFFIX);
		Files.write(old, new byte[0]);
		Files.write(young, new byte[0]);
		Files.setLastModifiedTime(old, FileTime.from(NOW.minus(Duration.ofDays(2))));
		// Could be a client that is starting: created its lock file, not locked it yet.
		Files.setLastModifiedTime(young, FileTime.from(NOW.minus(Duration.ofMinutes(1))));

		openQueue();
		assertFalse(Files.exists(old));
		assertTrue(Files.exists(young));
	}
}
