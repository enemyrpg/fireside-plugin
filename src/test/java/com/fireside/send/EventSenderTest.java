package com.fireside.send;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.networknt.schema.JsonSchema;
import com.fireside.Contract;
import com.fireside.contract.ContractPackage;
import com.fireside.event.AccountType;
import com.fireside.event.Event;
import com.fireside.event.EventJson;
import com.fireside.event.Kc;
import com.fireside.event.SessionStart;
import com.fireside.event.UuidV7Generator;
import com.fireside.net.IngestClient;
import com.fireside.net.VerifyClient;
import com.fireside.queue.EventQueue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The sender against a mock server: every status code, backoff, the contract
 * check, and the server going away and coming back without losing events.
 */
public class EventSenderTest
{
	private static final Duration WAIT = Duration.ofSeconds(15);

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final OkHttpClient http = new OkHttpClient();
	private final EventJson json = new EventJson(RuneLiteAPI.GSON);
	private final UuidV7Generator ids = new UuidV7Generator();
	private final String sessionId = ids.next();
	private final LinkedBlockingQueue<SenderStatus> statuses = new LinkedBlockingQueue<>();
	private final List<ScheduledExecutorService> executors = new ArrayList<>();
	/** Each sender's queue, to read its file. */
	private final Map<EventSender, EventQueue> queues = new ConcurrentHashMap<>();

	private FakeIngestServer server;
	private EventSender sender;
	private SenderSettings settings;

	@Before
	public void setUp() throws Exception
	{
		// An explicit port, so MockWebServer sets SO_REUSEADDR and a restart can bind it again.
		server = new FakeIngestServer().start(freePort());
		settings = new SenderSettings(true, server.url(), FakeIngestServer.KEY);
	}

	@After
	public void tearDown() throws Exception
	{
		if (sender != null)
		{
			sender.shutdown();
		}
		for (ScheduledExecutorService executor : executors)
		{
			executor.shutdown();
		}
		server.stop();
	}

	private static int freePort() throws Exception
	{
		try (java.net.ServerSocket socket = new java.net.ServerSocket(0))
		{
			return socket.getLocalPort();
		}
	}

	private Path queueDir()
	{
		return folder.getRoot().toPath().resolve("queue");
	}

	/** Delays for most tests: the hourly timer never fires, the rest is short. */
	private static final EventSender.Timing TIMING = new EventSender.Timing(Duration.ofHours(1),
		Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofHours(1));

	/** A sender with a short backoff and no hourly sync in practice (tests trigger syncs themselves). */
	private EventSender newSender(SenderSettings initial)
	{
		return newSender(initial, TIMING);
	}

	private EventSender newSender(SenderSettings initial, EventSender.Timing timing)
	{
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
		executor.setRemoveOnCancelPolicy(true);
		executors.add(executor);
		EventQueue queue = new EventQueue(Filepath.Unchecked.getRooted(queueDir()), RuneLiteAPI.GSON,
			Clock.systemUTC());
		EventSender s = new EventSender(executor, queue, json, new IngestClient(http, RuneLiteAPI.GSON),
			new VerifyClient(http, RuneLiteAPI.GSON),
			new Backoff(Duration.ofMillis(40), Duration.ofMillis(200), new Random(1)),
			Clock.systemUTC(), timing, statuses::add);
		queues.put(s, queue);
		s.start(initial);
		return s;
	}

	private EventSender startSender() throws Exception
	{
		return startSender(TIMING);
	}

	private EventSender startSender(EventSender.Timing timing) throws Exception
	{
		sender = newSender(settings, timing);
		sender.flush().get();
		if (settings.isEnabled() && settings.isConfigured())
		{
			// The start-up check, so it does not race with the events a test submits.
			await("start-up check", s -> !s.getConnection().isChecking()
				&& (s.getConnection().getLastContactAt() != null || s.getConnection().getConsecutiveFailures() > 0
				|| s.getState() == SenderStatus.State.STOPPED || s.getState() == SenderStatus.State.HELD));
		}
		return sender;
	}

	private List<String> submit(EventSender s, int count)
	{
		List<String> submitted = new ArrayList<>();
		for (int i = 0; i < count; i++)
		{
			Event event = Event.create(ids, 1234567890123456789L, Instant.now(), sessionId,
				Kc.builder().boss("Vorkath").killCount(i + 1).build());
			submitted.add(event.getEventId());
			s.submit(event);
		}
		return submitted;
	}

	private String submitSessionStart(EventSender s)
	{
		Event event = Event.create(ids, 1234567890123456789L, Instant.now(), sessionId,
			new SessionStart("Test Main", AccountType.NORMAL, 301, Collections.emptyList(), "0.2.0"));
		s.submit(event);
		return event.getEventId();
	}

	/** Waits {@code ms} and checks that nothing was sent in that time. */
	private void assertNoBatchFor(long ms) throws Exception
	{
		int before = server.batches.size();
		TimeUnit.MILLISECONDS.sleep(ms);
		sender.flush().get();
		assertEquals(before, server.batches.size());
	}

	private SenderStatus await(String what, Predicate<SenderStatus> condition) throws Exception
	{
		// Runs after every task posted so far, so the status reflects them.
		sender.flush().get();
		long deadline = System.nanoTime() + WAIT.toNanos();
		SenderStatus current = sender.getStatus();
		while (!condition.test(current))
		{
			long left = deadline - System.nanoTime();
			if (left <= 0)
			{
				fail("Timed out waiting for " + what + "; last status " + current);
			}
			SenderStatus next = statuses.poll(left, TimeUnit.NANOSECONDS);
			current = next != null ? sender.getStatus() : current;
		}
		return current;
	}

	private SenderStatus awaitEmptyQueue() throws Exception
	{
		return await("empty queue", s -> s.getState() == SenderStatus.State.IDLE && s.getQueueSize() == 0);
	}

	private List<JsonObject> errorLog() throws Exception
	{
		Path file = queueDir().resolve(EventQueue.REJECTED_FILE);
		if (!Files.exists(file))
		{
			return Collections.emptyList();
		}
		return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
			.map(l -> new JsonParser().parse(l).getAsJsonObject())
			.collect(Collectors.toList());
	}

	private List<String> pendingLines() throws Exception
	{
		Path file = Filepath.Unchecked.getPath(queues.get(sender).pendingFile());
		return Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : Collections.emptyList();
	}

	// ---- 200 ------------------------------------------------------------------

	@Test
	public void sendsValidBatchesAndRemovesConfirmedEvents() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 3);
		sender.syncNow();
		SenderStatus done = awaitEmptyQueue();

		assertEquals(submitted, server.stored);
		assertEquals(1, server.batches.size());
		assertEquals(3, done.getLastSentCount());
		assertNotNull(done.getLastSentAt());
		assertEquals(1, server.verifyCalls);
		assertTrue(pendingLines().isEmpty());

		FakeIngestServer.Batch batch = server.batches.get(0);
		assertEquals("Bearer " + FakeIngestServer.KEY, batch.authorization);
		assertTrue(batch.contentType, batch.contentType.startsWith("application/json"));
		JsonSchema request = ContractPackage.schema("schema/api/ingest-request.json");
		assertTrue(ContractPackage.validate(request, batch.body).isEmpty());
		JsonSchema event = ContractPackage.schema("schema/event.json");
		new JsonParser().parse(batch.body).getAsJsonObject().getAsJsonArray("events").forEach(e ->
			assertTrue(ContractPackage.validate(event, e.toString()).isEmpty()));
	}

	// ---- Triggers ---------------------------------------------------------------

	@Test
	public void nothingIsSentBetweenTriggers() throws Exception
	{
		startSender();
		// Far more than the old threshold of 50, and a config change that changes nothing.
		submit(sender, 120);
		sender.updateSettings(settings);
		assertNoBatchFor(500);
		assertEquals(0, server.batches.size());
		assertEquals(120, sender.getStatus().getQueueSize());
		assertNull(sender.getStatus().getLastSyncAt());
	}

	@Test
	public void logoutSyncs() throws Exception
	{
		startSender();
		submit(sender, 2);
		sender.onLogout();
		SenderStatus done = awaitEmptyQueue();
		assertEquals(2, server.stored.size());
		assertNotNull(done.getLastSyncAt());
	}

	@Test
	public void syncNowSyncs() throws Exception
	{
		startSender();
		submit(sender, 3);
		sender.syncNow();
		SenderStatus done = awaitEmptyQueue();
		assertEquals(1, server.batches.size());
		assertNotNull(done.getLastSyncAt());
	}

	@Test
	public void loginSyncsOnceWhenItsSessionStartIsQueued() throws Exception
	{
		startSender();
		List<String> left = submit(sender, 2); // left from before, e.g. a crash
		int verifies = server.verifyCalls;
		sender.onLogin();
		await("login check", s -> server.verifyCalls == verifies + 1 && !s.getConnection().isChecking());
		// session.start comes a tick or more after the login: nothing is sent before it.
		assertNoBatchFor(300);
		assertEquals(0, server.batches.size());

		String start = submitSessionStart(sender);
		awaitEmptyQueue();
		assertEquals(1, server.batches.size());
		List<String> expected = new ArrayList<>(left);
		expected.add(start);
		assertEquals(expected, server.stored);

		// Later events, and a second session.start (a world hop), wait for the next trigger.
		submit(sender, 1);
		submitSessionStart(sender);
		assertNoBatchFor(300);
		assertEquals(1, server.batches.size());
	}

	@Test
	public void loginWithoutSessionStartIsForgottenAndAHopSendsNothing() throws Exception
	{
		startSender(new EventSender.Timing(Duration.ofHours(1), Duration.ofMillis(50), Duration.ofMillis(100),
			Duration.ofMillis(200)));
		submit(sender, 2);
		sender.onLogin();
		// No session.start within the timeout: the login is forgotten.
		assertNoBatchFor(500);
		// A world hop: a session.start without a login.
		submitSessionStart(sender);
		assertNoBatchFor(300);
		assertEquals(0, server.batches.size());
		assertEquals(3, sender.getStatus().getQueueSize());
	}

	@Test
	public void logoutAndSendingOffForgetTheLogin() throws Exception
	{
		startSender();
		int verifies = server.verifyCalls;
		sender.onLogin();
		await("login check", s -> server.verifyCalls == verifies + 1 && !s.getConnection().isChecking());
		sender.onLogout(); // before the session.start: the queue is empty, nothing to send
		sender.flush().get();
		submitSessionStart(sender);
		assertNoBatchFor(300);
		assertEquals(0, server.batches.size());

		sender.onLogin();
		sender.updateSettings(new SenderSettings(false, server.url(), FakeIngestServer.KEY));
		sender.updateSettings(settings);
		submitSessionStart(sender);
		assertNoBatchFor(300);
		assertEquals(0, server.batches.size());
	}

	@Test
	public void aPurpleSyncsTheWholeQueueShortlyAfter() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 3);
		sender.syncSoon();
		sender.syncSoon(); // a second purple of the same raid
		awaitEmptyQueue();
		assertEquals(1, server.batches.size());
		assertEquals(submitted, server.stored);
	}

	@Test
	public void theTimerIsMeasuredFromTheLastSuccessfulSync() throws Exception
	{
		Duration interval = Duration.ofMillis(1500);
		startSender(new EventSender.Timing(interval, Duration.ofMillis(50), Duration.ofMillis(100),
			Duration.ofHours(1)));
		submit(sender, 1);
		sender.syncNow();
		SenderStatus synced = awaitEmptyQueue();
		assertEquals(synced.getLastSyncAt().plus(interval), synced.getNextSyncAt());

		// A failed sync does not move the timer.
		Instant next = synced.getNextSyncAt();
		submit(sender, 1);
		server.script.add(batch -> new MockResponse().setResponseCode(503));
		sender.syncNow();
		await("retrying", s -> s.getState() == SenderStatus.State.RETRYING);
		assertEquals(next, sender.getStatus().getNextSyncAt());
		SenderStatus retried = awaitEmptyQueue();
		assertEquals(retried.getLastSyncAt().plus(interval), retried.getNextSyncAt());

		// Nothing is sent until the timer, then it syncs on its own.
		Instant lastSync = retried.getLastSyncAt();
		int batches = server.batches.size();
		submit(sender, 2);
		sender.flush().get();
		assertEquals(batches, server.batches.size());
		SenderStatus timed = await("timer sync", s -> s.getQueueSize() == 0 && s.getLastSyncAt() != null
			&& s.getLastSyncAt().isAfter(lastSync));
		assertEquals(batches + 1, server.batches.size());
		assertFalse(Duration.between(lastSync, timed.getLastSyncAt()).compareTo(interval) < 0);
	}

	@Test
	public void theTimerWithAnEmptyQueueOnlyStartsAgain() throws Exception
	{
		Duration interval = Duration.ofMillis(300);
		startSender(new EventSender.Timing(interval, Duration.ofMillis(50), Duration.ofMillis(100),
			Duration.ofHours(1)));
		Instant first = sender.getStatus().getNextSyncAt();
		await("timer again", s -> s.getNextSyncAt() != null && s.getNextSyncAt().isAfter(first));
		assertEquals(0, server.batches.size());
		assertNull(sender.getStatus().getLastSyncAt());
	}

	@Test
	public void largeQueueGoesInBatchesOfAtMost500() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 1201);
		sender.syncNow();
		awaitEmptyQueue();
		List<Integer> sizes = server.batches.stream().map(b -> b.eventIds.size()).collect(Collectors.toList());
		// One sync, drained over several batches.
		assertEquals(Arrays.asList(500, 500, 201), sizes);
		assertEquals(submitted, server.stored);
		for (FakeIngestServer.Batch b : server.batches)
		{
			assertTrue(b.body.getBytes(StandardCharsets.UTF_8).length <= EventSender.MAX_BATCH_BYTES);
		}
	}

	@Test
	public void mixedResponseRemovesConfirmedLogsRejectedAndKeepsTheRest() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 5);
		server.script.add(batch ->
		{
			String body = "{\"accepted\":[\"" + batch.eventIds.get(0) + "\"],"
				+ "\"duplicates\":[\"" + batch.eventIds.get(1).toUpperCase(Locale.ROOT) + "\"],"
				+ "\"rejected\":[{\"index\":2,\"eventId\":\"" + batch.eventIds.get(2) + "\",\"error\":\"payload.boss: Too small\"},"
				+ "{\"index\":3,\"eventId\":null,\"error\":\"eventId: Invalid input\"}]}";
			return FakeIngestServer.json(200, body);
		});
		sender.syncNow();
		SenderStatus status = await("one left", s -> s.getQueueSize() == 1 && s.getRejectedCount() == 2
			&& s.getState() == SenderStatus.State.IDLE);
		assertEquals(2, status.getLastSentCount());

		List<JsonObject> log = errorLog();
		assertEquals(2, log.size());
		assertEquals(submitted.get(2), log.get(0).getAsJsonObject("event").get("eventId").getAsString());
		assertEquals("payload.boss: Too small", log.get(0).get("error").getAsString());
		assertEquals(200, log.get(0).get("httpStatus").getAsInt());
		assertTrue(log.get(0).has("loggedAt"));
		assertEquals(submitted.get(3), log.get(1).getAsJsonObject("event").get("eventId").getAsString());
		assertEquals("eventId: Invalid input", log.get(1).get("error").getAsString());

		// The event the server didn't mention is still queued and goes next time.
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(submitted.get(4), server.batches.get(1).eventIds.get(0));
	}

	@Test
	public void unreadable200IsTemporary() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 2);
		server.script.add(batch -> FakeIngestServer.json(200, "<html>proxy</html>"));
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(2, server.batches.size());
		assertEquals(submitted, server.stored);
		assertTrue(errorLog().isEmpty());
	}

	// ---- 400, 413 --------------------------------------------------------------

	@Test
	public void badRequestMovesTheBatchToTheErrorLog() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 3);
		server.script.add(batch -> FakeIngestServer.json(400,
			"{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid JSON\",\"details\":[]}}"));
		sender.syncNow();
		SenderStatus status = await("error log", s -> s.getRejectedCount() == 3 && s.getQueueSize() == 0
			&& s.getState() == SenderStatus.State.IDLE);
		assertNull(status.getLastSentAt());
		List<JsonObject> log = errorLog();
		assertEquals(submitted, log.stream().map(e -> e.getAsJsonObject("event").get("eventId").getAsString())
			.collect(Collectors.toList()));
		assertEquals("Invalid JSON", log.get(0).get("error").getAsString());
		assertEquals(400, log.get(0).get("httpStatus").getAsInt());
	}

	@Test
	public void tooLargeSplitsTheBatch() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 10);
		server.script.add(batch -> new MockResponse().setResponseCode(413));
		sender.syncNow();
		awaitEmptyQueue();
		List<Integer> sizes = server.batches.stream().map(b -> b.eventIds.size()).collect(Collectors.toList());
		assertEquals(Arrays.asList(10, 5, 5), sizes);
		assertEquals(submitted, server.stored);
		assertTrue(errorLog().isEmpty());
	}

	@Test
	public void singleEventTooLargeGoesToTheErrorLog() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 1);
		server.script.add(batch -> new MockResponse().setResponseCode(413));
		sender.syncNow();
		await("error log", s -> s.getRejectedCount() == 1 && s.getQueueSize() == 0);
		JsonObject entry = errorLog().get(0);
		assertEquals(413, entry.get("httpStatus").getAsInt());
		assertEquals(submitted.get(0), entry.getAsJsonObject("event").get("eventId").getAsString());
	}

	// ---- 401, 404, redirect ------------------------------------------------------

	@Test
	public void unauthorizedStopsUntilTheKeyChanges() throws Exception
	{
		startSender();
		submit(sender, 2);
		server.script.add(batch -> new MockResponse().setResponseCode(401));
		sender.syncNow();
		SenderStatus stopped = await("stopped", s -> s.getState() == SenderStatus.State.STOPPED);
		assertEquals(SenderStatus.StopReason.UNAUTHORIZED, stopped.getStopReason());
		assertEquals(2, stopped.getQueueSize());

		// Sync now and logout do nothing while stopped.
		submit(sender, 50);
		sender.syncNow();
		sender.onLogout();
		sender.flush().get();
		assertEquals(1, server.batches.size());

		// A new key resumes the pending sync.
		sender.updateSettings(new SenderSettings(true, server.url(), "fs_other_key"));
		sender.updateSettings(settings);
		awaitEmptyQueue();
		assertEquals(52, server.stored.size());
	}

	@Test
	public void notFoundStopsUntilTestConnectionSucceeds() throws Exception
	{
		startSender();
		submit(sender, 2);
		server.script.add(batch -> new MockResponse().setResponseCode(404));
		sender.syncNow();
		SenderStatus stopped = await("stopped", s -> s.getState() == SenderStatus.State.STOPPED);
		assertEquals(SenderStatus.StopReason.NOT_FOUND, stopped.getStopReason());
		assertTrue(stopped.getDetail().contains("404"));

		// A failed test does not resume sending.
		int verifies = server.verifyCalls;
		server.verifyOverride = new MockResponse().setResponseCode(503);
		sender.testConnection();
		await("test done", s -> server.verifyCalls == verifies + 1 && !s.getConnection().isManualCheck());
		assertEquals(SenderStatus.State.STOPPED, sender.getStatus().getState());

		server.verifyOverride = null;
		sender.testConnection();
		awaitEmptyQueue();
		assertEquals(2, server.stored.size());
	}

	@Test
	public void unauthorizedVerifyStops() throws Exception
	{
		settings = new SenderSettings(true, server.url(), "fs_revoked_key");
		startSender();
		submit(sender, 1);
		sender.syncNow();
		SenderStatus stopped = await("stopped", s -> s.getState() == SenderStatus.State.STOPPED);
		assertEquals(SenderStatus.StopReason.UNAUTHORIZED, stopped.getStopReason());
		assertEquals(0, server.batches.size());
	}

	@Test
	public void redirectStopsAndIsNotFollowed() throws Exception
	{
		startSender();
		submit(sender, 1);
		server.script.add(batch -> new MockResponse().setResponseCode(301)
			.setHeader("Location", "https://example.invalid/"));
		sender.syncNow();
		SenderStatus stopped = await("stopped", s -> s.getState() == SenderStatus.State.STOPPED);
		assertEquals(SenderStatus.StopReason.REDIRECT, stopped.getStopReason());
		assertEquals(1, server.batches.size());
		assertEquals(1, stopped.getQueueSize());
	}

	// ---- 429, 5xx, network ------------------------------------------------------

	@Test
	public void rateLimitedRespectsRetryAfter() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 1);
		server.script.add(batch -> new MockResponse().setResponseCode(429).setHeader("Retry-After", "1"));
		sender.syncNow();
		await("retrying", s -> s.getState() == SenderStatus.State.RETRYING && s.getRetryAt() != null);
		awaitEmptyQueue();
		assertEquals(submitted, server.stored);
		long gap = server.batches.get(1).receivedAtNanos - server.batches.get(0).receivedAtNanos;
		assertTrue("waited " + gap / 1_000_000 + " ms", gap >= TimeUnit.MILLISECONDS.toNanos(950));
	}

	@Test
	public void serverErrorsBackOffAndRetry() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 3);
		server.script.add(batch -> new MockResponse().setResponseCode(500));
		server.script.add(batch -> new MockResponse().setResponseCode(503));
		server.script.add(batch -> new MockResponse().setResponseCode(502));
		sender.syncNow();
		SenderStatus retrying = await("retrying", s -> s.getState() == SenderStatus.State.RETRYING);
		assertTrue(retrying.getDetail(), retrying.getDetail().contains("HTTP 50"));
		awaitEmptyQueue();
		assertEquals(4, server.batches.size());
		assertEquals(submitted, server.stored);
	}

	@Test
	public void responseLostAfterTheServerStoredTheBatchLosesNothing() throws Exception
	{
		startSender();
		List<String> submitted = submit(sender, 4);
		// The server stores the events, then the connection drops before the answer.
		server.script.add(batch ->
		{
			server.acceptAll(batch);
			return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
		});
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(submitted, server.stored);
		assertEquals(2, server.batches.size());
		assertEquals(submitted, server.batches.get(1).eventIds);
	}

	@Test
	public void serverGoesDownAndComesBackWithoutLosingEvents() throws Exception
	{
		int port = server.server.getPort();
		startSender();
		List<String> submitted = new ArrayList<>(submit(sender, 30));
		sender.syncNow();
		awaitEmptyQueue();

		server.stop();
		submitted.addAll(submit(sender, 700));
		sender.syncNow();
		await("retrying while down", s -> s.getState() == SenderStatus.State.RETRYING);
		submitted.addAll(submit(sender, 20)); // still collecting while the server is away

		FakeIngestServer restarted = new FakeIngestServer();
		restarted.stored.addAll(server.stored);
		server = restarted.start(port);
		awaitEmptyQueue();

		assertEquals(submitted, server.stored);
		assertEquals(new HashSet<>(submitted).size(), server.stored.size());
		assertTrue(pendingLines().isEmpty());
		assertTrue(errorLog().isEmpty());
	}

	// ---- Contract check ----------------------------------------------------------

	@Test
	public void tooOldServerHoldsTheQueue() throws Exception
	{
		// The version just below Contract.REQUIRED_VERSION (1.17.0, pb.records).
		server.contractVersion = "1.16.0";
		startSender();
		List<String> submitted = submit(sender, 60);
		sender.syncNow();
		SenderStatus held = await("held", s -> s.getState() == SenderStatus.State.HELD);
		assertEquals("1.16.0", held.getServerContract());
		assertEquals(60, held.getQueueSize());
		assertEquals(0, held.getRejectedCount());
		assertEquals(0, server.batches.size());

		// The server is updated; "Sync now" checks again.
		server.contractVersion = Contract.REQUIRED_VERSION;
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(submitted, server.stored);
	}

	@Test
	public void verifyNetworkErrorRetries() throws Exception
	{
		server.verifyOverride = new MockResponse().setResponseCode(503);
		startSender();
		submit(sender, 1);
		sender.syncNow();
		await("retrying", s -> s.getState() == SenderStatus.State.RETRYING);
		server.verifyOverride = null;
		awaitEmptyQueue();
		assertEquals(1, server.stored.size());
	}

	// ---- Config, disk and shutdown -----------------------------------------------

	@Test
	public void nothingIsSentWhileOffOrNotConfigured() throws Exception
	{
		settings = new SenderSettings(false, server.url(), FakeIngestServer.KEY);
		startSender();
		submit(sender, 51);
		sender.syncNow();
		sender.flush().get();
		assertEquals(SenderStatus.State.OFF, sender.getStatus().getState());
		assertNull(sender.getStatus().getNextSyncAt());

		sender.updateSettings(new SenderSettings(true, "", FakeIngestServer.KEY));
		sender.syncNow();
		sender.flush().get();
		assertEquals(SenderStatus.State.NOT_CONFIGURED, sender.getStatus().getState());
		assertEquals(0, server.verifyCalls);
		assertEquals(0, server.batches.size());
		assertEquals(51, sender.getStatus().getQueueSize());

		// Turning it on only checks the connection; the next trigger sends.
		sender.updateSettings(new SenderSettings(true, server.url(), FakeIngestServer.KEY));
		await("checked", s -> server.verifyCalls == 1 && !s.getConnection().isChecking());
		assertNoBatchFor(200);
		assertEquals(0, server.batches.size());
		sender.syncNow();
		awaitEmptyQueue();
	}

	@Test
	public void queueSurvivesARestartOfTheSender() throws Exception
	{
		settings = new SenderSettings(false, server.url(), FakeIngestServer.KEY);
		startSender();
		List<String> submitted = submit(sender, 5);
		sender.flush().get();
		sender.shutdown();
		// Runs after the shutdown task, so the old queue is closed.
		sender.flush().get();

		sender = newSender(new SenderSettings(true, server.url(), FakeIngestServer.KEY));
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(submitted, server.stored);
	}

	@Test
	public void flushWritesToDiskWithoutWaitingForTheNetwork() throws Exception
	{
		startSender();
		// The server takes the request and never answers.
		server.script.add(batch -> new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
		submit(sender, 2);
		sender.syncNow();
		await("sending", s -> s.getState() == SenderStatus.State.SENDING);

		submit(sender, 100);
		sender.flush().get(2, TimeUnit.SECONDS);
		assertEquals(102, pendingLines().size());
		assertEquals(SenderStatus.State.SENDING, sender.getStatus().getState());
	}

	@Test
	public void logsNeverContainTheKeyOrEventContents() throws Exception
	{
		ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)
			org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
		ch.qos.logback.classic.Level oldLevel = root.getLevel();
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
			new ch.qos.logback.core.read.ListAppender<>();
		appender.start();
		root.addAppender(appender);
		root.setLevel(ch.qos.logback.classic.Level.ALL);
		try
		{
			startSender();
			submit(sender, 3);
			server.script.add(batch -> new MockResponse().setResponseCode(503));
			server.script.add(batch -> FakeIngestServer.json(400, "{\"error\":{\"message\":\"bad\"}}"));
			server.script.add(batch -> new MockResponse().setResponseCode(401));
			sender.syncNow();
			await("error log", s -> s.getRejectedCount() == 3);
			submit(sender, 1);
			sender.syncNow();
			await("stopped", s -> s.getState() == SenderStatus.State.STOPPED);
		}
		finally
		{
			root.detachAppender(appender);
			root.setLevel(oldLevel);
		}
		assertFalse(appender.list.isEmpty());
		for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list)
		{
			String message = event.getFormattedMessage();
			assertFalse(message, message.contains(FakeIngestServer.KEY));
			assertFalse(message, message.contains("Vorkath"));
		}
	}

	@Test
	public void flushAfterShutdownReturnsAtOnce() throws Exception
	{
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		executor.shutdown();
		EventSender s = new EventSender(executor, new EventQueue(Filepath.Unchecked.getRooted(queueDir()),
			RuneLiteAPI.GSON, Clock.systemUTC()), json, new IngestClient(http, RuneLiteAPI.GSON),
			new VerifyClient(http, RuneLiteAPI.GSON), new Backoff(Duration.ofMillis(1), Duration.ofMillis(1),
			new Random()), Clock.systemUTC(), TIMING, status -> {});
		assertTrue(s.flush().isDone());
		s.submit(Event.create(ids, 1L, Instant.now(), sessionId, Kc.builder().boss("x").killCount(1).build()));
		assertFalse(Files.exists(queueDir()));
	}

	// ---- Several clients ------------------------------------------------------------

	/** Waits until {@code condition} holds, checking after every status change (any sender). */
	private void waitUntil(String what, BooleanSupplier condition) throws Exception
	{
		long deadline = System.nanoTime() + WAIT.toNanos();
		while (!condition.getAsBoolean())
		{
			if (System.nanoTime() > deadline)
			{
				fail("Timed out waiting for " + what);
			}
			statuses.poll(20, TimeUnit.MILLISECONDS);
		}
	}

	private static boolean emptyAndIdle(EventSender s)
	{
		SenderStatus status = s.getStatus();
		return status.getState() == SenderStatus.State.IDLE && status.getQueueSize() == 0;
	}

	/** A second client: started, its start-up check done. */
	private EventSender startOtherClient() throws Exception
	{
		EventSender other = newSender(settings);
		other.flush().get();
		waitUntil("start-up check of the other client", () -> !other.getStatus().getConnection().isChecking()
			&& other.getStatus().getConnection().getLastContactAt() != null);
		return other;
	}

	/** Stops a client with its events still queued (e.g. the server was down) and waits until its queue is closed. */
	private static void closeWithEventsLeft(EventSender s) throws Exception
	{
		s.flush().get();
		s.shutdown();
		s.flush().get();
	}

	/** The queue folders of clients, without lock files. */
	private List<String> clientFolders() throws Exception
	{
		try (Stream<Path> list = Files.list(queueDir().resolve(EventQueue.CLIENTS_DIR)))
		{
			return list.filter(Files::isDirectory).map(p -> p.getFileName().toString()).collect(Collectors.toList());
		}
	}

	@Test
	public void twoClientsSendingAtTheSameTimeSendEachEventOnce() throws Exception
	{
		startSender();
		EventSender other = startOtherClient();
		Set<String> mine = new HashSet<>();
		Set<String> theirs = new HashSet<>();
		for (int round = 0; round < 5; round++)
		{
			mine.addAll(submit(sender, 20));
			theirs.addAll(submit(other, 20));
			sender.syncNow();
			other.syncNow();
		}
		// Runs after the submits and syncs above, so the statuses below are not from before them.
		sender.flush().get();
		other.flush().get();
		waitUntil("both queues sent", () -> emptyAndIdle(sender) && emptyAndIdle(other));

		Set<String> all = new HashSet<>(mine);
		all.addAll(theirs);
		assertEquals(all, new HashSet<>(server.stored));
		int sent = 0;
		for (FakeIngestServer.Batch batch : server.batches)
		{
			sent += batch.eventIds.size();
			// Each client sends only its own events.
			assertTrue(mine.containsAll(batch.eventIds) || theirs.containsAll(batch.eventIds));
		}
		assertEquals("no event sent twice", all.size(), sent);
		assertEquals(2, clientFolders().size());
	}

	@Test
	public void eventsOfAClientThatClosedAreSentByTheOneStillPlaying() throws Exception
	{
		startSender();
		EventSender closing = startOtherClient();
		List<String> left = submit(closing, 4);
		closeWithEventsLeft(closing);
		assertEquals(2, clientFolders().size());

		List<String> mine = submit(sender, 2);
		sender.onLogout();
		awaitEmptyQueue();

		Set<String> all = new HashSet<>(left);
		all.addAll(mine);
		assertEquals(all, new HashSet<>(server.stored));
		assertEquals(all.size(), server.batches.stream().mapToInt(b -> b.eventIds.size()).sum());
		assertEquals(1, clientFolders().size());
	}

	@Test
	public void theHourlyTimerAlsoSendsTheEventsOfAClientThatClosed() throws Exception
	{
		startSender(new EventSender.Timing(Duration.ofMillis(400), Duration.ofMillis(50), Duration.ofMillis(100),
			Duration.ofHours(1)));
		EventSender closing = startOtherClient();
		List<String> left = submit(closing, 3);
		closeWithEventsLeft(closing);

		// This client's own queue is empty: the timer still finds the other one's events.
		waitUntil("the timer sent them", () -> server.stored.containsAll(left));
		assertEquals(3, server.stored.size());
		assertEquals(1, clientFolders().size());
	}

	@Test
	public void queueLeftByACrashedClientIsSentAtTheFirstSync() throws Exception
	{
		List<String> left = new ArrayList<>();
		StringBuilder lines = new StringBuilder();
		for (int i = 0; i < 3; i++)
		{
			Event event = Event.create(ids, 1234567890123456789L, Instant.now(), sessionId,
				Kc.builder().boss("Zulrah").killCount(i + 1).build());
			left.add(event.getEventId());
			lines.append(json.toJson(event)).append('\n');
		}
		// A crash leaves the folder; the OS has released the lock.
		Path crashed = queueDir().resolve(EventQueue.CLIENTS_DIR).resolve(UUID.randomUUID().toString());
		Files.createDirectories(crashed);
		Files.write(crashed.resolve(EventQueue.PENDING_FILE), lines.toString().getBytes(StandardCharsets.UTF_8));

		startSender();
		assertEquals(3, sender.getStatus().getQueueSize());
		assertEquals(0, server.batches.size());
		sender.syncNow();
		awaitEmptyQueue();
		assertEquals(left, server.stored);
		assertFalse(Files.exists(crashed));
	}
}
