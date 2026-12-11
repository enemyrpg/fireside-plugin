package com.fireside.send;

import com.fireside.event.Event;
import com.fireside.event.EventJson;
import com.fireside.event.EventType;
import com.fireside.net.IngestClient;
import com.fireside.net.IngestResponse;
import com.fireside.net.IngestResult;
import com.fireside.net.SemVer;
import com.fireside.net.VerifyClient;
import com.fireside.net.VerifyResult;
import com.fireside.queue.EventQueue;
import com.fireside.queue.QueuedEvent;
import com.fireside.queue.RejectedEvent;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;

/**
 * Writes events to the on-disk queue and sends them to the server in batches.
 * <p>
 * <b>Threading.</b> All queue and state changes happen on one single-thread
 * executor owned by the plugin; every public method only posts a task to it
 * and returns at once. HTTP runs on OkHttp's thread pool ({@code enqueue}),
 * and its callback posts the result back to the executor. So disk writes never
 * wait for the network, and at most one request (verify or batch) is in flight.
 * <p>
 * <b>When it sends.</b> Events are only sent in a <i>sync</i>, and a sync only
 * starts on one of these triggers:
 * <ul>
 * <li>Login ({@link #onLogin}): one sync after {@code verify}, started when the
 * login's {@code session.start} is queued, so it and anything left in the queue
 * go right away. The login is forgotten (no sync) at logout, when the sender
 * stops or sending is turned off, and if no {@code session.start} comes within
 * {@link Timing#getLoginSyncTimeout()}.</li>
 * <li>Logout ({@link #onLogout}).</li>
 * <li>"Sync now" ({@link #syncNow}).</li>
 * <li>A raid purple at raid end ({@link #syncSoon}): the whole queue, shortly after.</li>
 * <li>A timer: {@link #SYNC_INTERVAL} after the last successful sync (or after
 * start). With an empty queue it just starts again.</li>
 * </ul>
 * Nothing else sends: not the size of the queue, and not a change of settings
 * (that only checks the connection). A sync sends the whole queue in batches of
 * at most {@link #MAX_BATCH_EVENTS} events and {@link #MAX_BATCH_BYTES} bytes,
 * one after another. It is successful when the last batch is confirmed; then
 * the timer starts again and the sync listener runs (icon uploads). A sync that
 * fails stays pending: it is retried after the backoff, after a stop is fixed,
 * or when a held server is new enough.
 * <p>
 * Every client has its own queue ({@link EventQueue}). At start and at every
 * trigger, the queues of clients that are gone (closed with events left, or
 * crashed) are moved into this one first, so they go in the same sync.
 * <p>
 * <b>Statuses</b> (the {@code POST /ingest} statuses in fireside's {@code docs/api.md}):
 * <ul>
 * <li>200: confirmed events ({@code accepted} and {@code duplicates}) are removed;
 * {@code rejected} ones go to the error log. Nothing else is ever removed.</li>
 * <li>400: the whole batch goes to the error log (kept, not deleted).</li>
 * <li>401, 404 and redirects: sending stops until the URL or key changes or
 * "Test connection" succeeds.</li>
 * <li>413: the batch size is halved and it is tried again; a single event
 * that is still too large goes to the error log.</li>
 * <li>429, 5xx, network errors: exponential backoff (at most 5 min, with
 * jitter, at least {@code Retry-After}).</li>
 * </ul>
 * Before the first batch, the server's contract version is checked with
 * {@code verify}. If it is too old, the queue is held (not sent, not moved to
 * the error log) and, while a sync is pending, checked again every
 * {@link #HELD_RECHECK}.
 * <p>
 * <b>Connection status.</b> Every answer from the server updates a
 * {@link ConnectionStatus} ({@link SenderStatus#getConnection()}), and
 * {@code verify} also runs on its own, without sending: at start-up,
 * {@link Timing#getCheckDebounce()} after the URL, key or "Send data" changes,
 * at login ({@link #onLogin}) and on "Test connection" ({@link #testConnection}).
 * A temporary failure is retried with the same backoff as events, so while the
 * server is down it is checked at least every 5 minutes. After 401, 404 or a
 * redirect nothing is checked until the config changes or "Test connection"
 * succeeds. There is no polling while connected: the syncs confirm the
 * connection.
 */
@Slf4j
public class EventSender
{
	/** The longest time between two syncs: counted from the last successful one. */
	public static final Duration SYNC_INTERVAL = Duration.ofMinutes(60);
	/** From a raid purple to its sync, so several purples of one raid go together. */
	public static final Duration SYNC_SOON_DELAY = Duration.ofSeconds(5);
	/** How long a login waits for its {@code session.start} before it is forgotten without a sync. */
	public static final Duration LOGIN_SYNC_TIMEOUT = Duration.ofSeconds(60);
	public static final int MAX_BATCH_EVENTS = 500;
	/** Under the server's 1 MiB body limit, with room to spare. */
	public static final long MAX_BATCH_BYTES = 1_000_000;
	public static final Duration HELD_RECHECK = Duration.ofMinutes(5);
	/** From the last change of URL, key or "Send data" to the automatic {@code verify}. */
	public static final Duration CHECK_DEBOUNCE = Duration.ofSeconds(2);

	/** The sender's delays, so tests can make them short. */
	@Value
	public static class Timing
	{
		public static final Timing DEFAULT = new Timing(SYNC_INTERVAL, CHECK_DEBOUNCE, SYNC_SOON_DELAY,
			LOGIN_SYNC_TIMEOUT);

		/** The timer: the longest time between two syncs. */
		Duration syncInterval;
		/** Wait after a config change before the {@code verify}. */
		Duration checkDebounce;
		/** From {@link EventSender#syncSoon} to its sync. */
		Duration syncSoonDelay;
		/** How long {@link EventSender#onLogin} waits for {@code session.start}. */
		Duration loginSyncTimeout;
	}

	private enum Contract
	{
		UNKNOWN,
		OK,
		TOO_OLD,
	}

	private final ScheduledExecutorService executor;
	private final EventQueue queue;
	private final EventJson json;
	private final IngestClient ingest;
	private final VerifyClient verifier;
	private final Backoff backoff;
	private final Clock clock;
	private final Timing timing;
	private final Consumer<SenderStatus> listener;

	private volatile SenderStatus status = SenderStatus.STARTING_STATUS;
	/** Told the server's contract version after each verify, and null when the connection changes. */
	private volatile Consumer<SemVer> contractListener = version ->
	{
	};
	/** Runs after every successful sync that sent events. */
	private volatile Runnable syncListener = () ->
	{
	};

	// Everything below is only touched on the executor.
	private SenderSettings settings = SenderSettings.OFF;
	private boolean queueOpen;
	private boolean closed;
	/** Events serialized but not yet on disk (only while the disk fails). */
	private final List<String> unsaved = new ArrayList<>();
	@Nullable
	private String storageError;

	/** Bumped when the connection changes, so late results for the old one are ignored. */
	private int generation;
	private boolean busy;
	private boolean verifying;
	@Nullable
	private Call call;

	private final ConnectionState connection = new ConnectionState();
	/** A {@code verify} is due (start-up, config change, login, or one that failed and is retried). */
	private boolean checkWanted;
	/** "Test connection" was pressed and its {@code verify} has not started yet. */
	private boolean manualWanted;
	/** The {@code verify} in flight is (also) a "Test connection". */
	private boolean manualRunning;
	/** Until then nothing is sent or checked, so quick config changes give one {@code verify}. */
	@Nullable
	private Instant checkNotBefore;
	@Nullable
	private ScheduledFuture<?> debounceFuture;

	private Contract contract = Contract.UNKNOWN;
	@Nullable
	private String serverContract;
	@Nullable
	private Instant heldRecheckAt;

	@Nullable
	private SenderStatus.StopReason stopReason;
	@Nullable
	private String stopDetail;

	@Nullable
	private Instant retryAt;
	@Nullable
	private String retryDetail;
	@Nullable
	private ScheduledFuture<?> retryFuture;
	@Nullable
	private ScheduledFuture<?> heldFuture;

	/** A trigger came and its sync has not finished: batches may be sent. */
	private boolean syncWanted;
	/** A trigger came while a batch was in flight: events queued since then go in this sync too. */
	private boolean syncAgain;
	/** A login waits for its {@code session.start} to sync. */
	private boolean loginSyncArmed;
	@Nullable
	private ScheduledFuture<?> loginTimeoutFuture;
	@Nullable
	private ScheduledFuture<?> soonFuture;
	@Nullable
	private Instant lastSyncAt;
	/** When the timer syncs next. */
	@Nullable
	private Instant nextSyncAt;
	@Nullable
	private ScheduledFuture<?> syncFuture;

	/** Lowered after a 413 (e.g. a proxy with a smaller limit), until the connection changes. */
	private int batchEventLimit = MAX_BATCH_EVENTS;

	@Nullable
	private Instant lastSentAt;
	private int lastSentCount;

	/**
	 * @param listener gets a new status after every change, on the executor
	 */
	public EventSender(ScheduledExecutorService executor, EventQueue queue, EventJson json, IngestClient ingest,
		VerifyClient verifier, Backoff backoff, Clock clock, Timing timing, Consumer<SenderStatus> listener)
	{
		this.executor = executor;
		this.queue = queue;
		this.json = json;
		this.ingest = ingest;
		this.verifier = verifier;
		this.backoff = backoff;
		this.clock = clock;
		this.timing = timing;
		this.listener = listener;
	}

	// ---- Public API: thread-safe, never blocks --------------------------------

	/**
	 * Gets the server's contract version after every successful {@code verify}
	 * (any version, also one too old for events), and {@code null} when the
	 * connection changes. Called on the executor; must not block. Set it before
	 * {@link #start}. Used by the icon uploader.
	 */
	public void setContractListener(Consumer<SemVer> listener)
	{
		contractListener = listener;
	}

	/**
	 * Runs on the executor after every successful sync that sent events. Must
	 * not block. Set it before {@link #start}. Used by the icon uploader.
	 */
	public void setSyncListener(Runnable listener)
	{
		syncListener = listener;
	}

	/** Opens the queue, checks the connection (without sending) and starts the sync timer. */
	public void start(SenderSettings initial)
	{
		post(() ->
		{
			settings = initial;
			checkWanted = true;
			openQueue();
			armTimer(clock.instant().plus(timing.getSyncInterval()));
			trySend(false);
			publish();
		});
	}

	public void updateSettings(SenderSettings newSettings)
	{
		post(() -> applySettings(newSettings));
	}

	/** Queues an event. Create the event (and its ID) when it happens, then call this. */
	public void submit(Event event)
	{
		post(() ->
		{
			String line;
			try
			{
				line = json.toJson(event);
			}
			catch (RuntimeException e)
			{
				log.warn("Could not serialize a {} event", event.getType().wireName(), e);
				return;
			}
			unsaved.add(line);
			persist();
			if (loginSyncArmed && event.getType() == EventType.SESSION_START)
			{
				// The login's session.start is queued: send it and anything left right away.
				disarmLogin();
				requestSync(false);
			}
			publish();
		});
	}

	/** "Sync now": a sync that skips a backoff wait and checks a held server again. */
	public void syncNow()
	{
		post(() ->
		{
			clearRetry();
			requestSync(true);
			publish();
		});
	}

	/** At logout. Queue {@code session.end} and the last snapshot before calling this. */
	public void onLogout()
	{
		post(() ->
		{
			disarmLogin();
			requestSync(false);
			publish();
		});
	}

	/**
	 * A sync of the whole queue {@link Timing#getSyncSoonDelay()} from now (a
	 * raid purple at raid end). More calls before then give the same sync.
	 */
	public void syncSoon()
	{
		post(() ->
		{
			if (closed || soonFuture != null)
			{
				return;
			}
			soonFuture = executor.schedule(() -> safely(() ->
			{
				soonFuture = null;
				requestSync(false);
				publish();
			}), timing.getSyncSoonDelay().toMillis(), TimeUnit.MILLISECONDS);
		});
	}

	/**
	 * "Test connection": a {@code verify} now (after the request in flight, if
	 * any), also while sending is stopped. Success clears a stop and updates
	 * the contract check. Does nothing while sending is off or the URL or key
	 * is missing: nothing is sent then.
	 */
	public void testConnection()
	{
		post(() ->
		{
			if (closed || !settings.isEnabled() || !settings.isConfigured())
			{
				return;
			}
			clearRetry();
			if (busy && verifying)
			{
				// The verify in flight answers the test too.
				manualRunning = true;
			}
			else
			{
				manualWanted = true;
				trySend(true);
			}
			publish();
		});
	}

	/**
	 * At login (not on world hops or region loads; the caller filters those):
	 * checks the connection once, and syncs when the login's
	 * {@code session.start} is queued. Without one within
	 * {@link Timing#getLoginSyncTimeout()} the login is forgotten without a sync.
	 */
	public void onLogin()
	{
		post(() ->
		{
			if (closed)
			{
				return;
			}
			if (!checkWanted && !(busy && verifying))
			{
				checkWanted = true;
			}
			if (settings.isEnabled() && settings.isConfigured())
			{
				armLogin();
			}
			trySend(false);
			publish();
		});
	}

	/**
	 * An answer from an icon endpoint (another thread): {@code ok} for a
	 * successful one, otherwise a temporary failure (network, 5xx, 429). Only
	 * updates the connection status; icons have their own retries.
	 */
	public void onIconContact(boolean ok, boolean rateLimited)
	{
		post(() ->
		{
			if (closed || !settings.isEnabled() || !settings.isConfigured())
			{
				return;
			}
			if (ok)
			{
				connection.success(clock.instant());
			}
			else
			{
				connection.failure(rateLimited ? "Too many requests (HTTP 429)." : "An icon request failed.",
					rateLimited);
			}
			publish();
		});
	}

	/**
	 * Completes when every event submitted before this call is on disk. Never
	 * waits for the network. For {@code ClientShutdown.waitFor}.
	 */
	public Future<?> flush()
	{
		try
		{
			return executor.submit(() -> safely(this::persist));
		}
		catch (RejectedExecutionException e)
		{
			return CompletableFuture.completedFuture(null);
		}
	}

	/**
	 * Writes what is left, cancels timers and the request in flight, and
	 * closes the queue: an empty one is deleted, one with events is left for
	 * the next client to send. The owner shuts the executor down afterwards
	 * (without waiting for it).
	 */
	public void shutdown()
	{
		post(() ->
		{
			persist();
			closed = true;
			disarmLogin();
			cancel(syncFuture);
			syncFuture = null;
			cancel(soonFuture);
			soonFuture = null;
			cancel(heldFuture);
			heldFuture = null;
			cancel(debounceFuture);
			debounceFuture = null;
			clearRetry();
			cancelInFlight();
			queue.close();
			queueOpen = false;
		});
	}

	/** The latest status (any thread). */
	public SenderStatus getStatus()
	{
		return status;
	}

	// ---- Executor only ----------------------------------------------------------

	private void openQueue()
	{
		try
		{
			queue.open();
			queueOpen = true;
			storageError = null;
		}
		catch (IOException e)
		{
			storageProblem("Can't open the event queue", e);
		}
	}

	private void persist()
	{
		if (unsaved.isEmpty())
		{
			return;
		}
		if (!queueOpen)
		{
			if (closed)
			{
				// Only a task that raced with shutdown gets here; like one posted after it.
				log.debug("Sender is shut down; {} event(s) not written", unsaved.size());
				unsaved.clear();
				return;
			}
			openQueue();
			if (!queueOpen)
			{
				return;
			}
		}
		try
		{
			queue.append(new ArrayList<>(unsaved));
			unsaved.clear();
			storageError = null;
		}
		catch (IOException e)
		{
			storageProblem("Can't write the event queue", e);
		}
	}

	private void applySettings(SenderSettings newSettings)
	{
		SenderSettings old = settings;
		settings = newSettings;
		boolean connectionChanged = !newSettings.sameConnection(old);
		if (connectionChanged || !newSettings.isEnabled())
		{
			cancelInFlight();
		}
		if (connectionChanged)
		{
			// A stop, a contract check or a backoff says nothing about the new server or key.
			stopReason = null;
			stopDetail = null;
			contract = Contract.UNKNOWN;
			serverContract = null;
			notifyContract(null);
			clearRetry();
			backoff.reset();
			batchEventLimit = MAX_BATCH_EVENTS;
			connection.reset();
		}
		if (!newSettings.isEnabled() || !newSettings.isConfigured())
		{
			// Nothing is sent now, and a login or trigger from before does not sync later.
			disarmLogin();
			syncWanted = false;
		}
		if (connectionChanged || (newSettings.isEnabled() && !old.isEnabled()))
		{
			checkWanted = true;
			debounceCheck();
		}
		// Only checks the connection; a change of settings never starts a sync.
		trySend(false);
		publish();
	}

	/** Holds checks and sending for the check debounce; every new change starts the wait again. */
	private void debounceCheck()
	{
		Duration checkDebounce = timing.getCheckDebounce();
		checkNotBefore = clock.instant().plus(checkDebounce);
		cancel(debounceFuture);
		debounceFuture = executor.schedule(() -> safely(() ->
		{
			debounceFuture = null;
			checkNotBefore = null;
			trySend(false);
			publish();
		}), checkDebounce.toMillis(), TimeUnit.MILLISECONDS);
	}

	private void trySend(boolean manual)
	{
		if (closed || !queueOpen || busy)
		{
			return;
		}
		if (!settings.isEnabled() || !settings.isConfigured())
		{
			return;
		}
		if (manualWanted)
		{
			// "Test connection" also works while stopped.
			startVerify(true);
			return;
		}
		if (stopReason != null)
		{
			return;
		}
		Instant now = clock.instant();
		if (checkNotBefore != null && now.isBefore(checkNotBefore))
		{
			return;
		}
		if (!manual && retryAt != null && now.isBefore(retryAt))
		{
			return;
		}
		if (checkWanted && (contract != Contract.OK || !syncWanted || queue.size() == 0))
		{
			// With a known contract and a sync to send, the batch checks the connection just as well.
			startVerify(false);
			return;
		}
		if (contract == Contract.TOO_OLD)
		{
			// Held: checked again only while a sync waits for the server to be updated.
			if (syncWanted && (manual || heldRecheckAt == null || !now.isBefore(heldRecheckAt)))
			{
				startVerify(false);
			}
			return;
		}
		if (!syncWanted)
		{
			return;
		}
		if (queue.size() == 0)
		{
			// Nothing to send: done without a request (not a successful sync, so no icons).
			syncWanted = false;
			return;
		}
		if (contract == Contract.UNKNOWN)
		{
			startVerify(false);
			return;
		}
		List<QueuedEvent> batch;
		try
		{
			batch = queue.head(batchEventLimit, MAX_BATCH_BYTES);
		}
		catch (IOException e)
		{
			storageProblem("Can't read the event queue", e);
			scheduleRetry("Can't read the event queue file.", null);
			return;
		}
		if (!batch.isEmpty())
		{
			startIngest(batch);
		}
	}

	private void startVerify(boolean manual)
	{
		int gen = generation;
		busy = true;
		verifying = true;
		manualWanted = false;
		manualRunning = manual;
		publish();
		try
		{
			call = verifier.verify(settings.getServerUrl(), settings.getApiKey(),
				result -> post(() -> onVerified(gen, result)));
		}
		catch (RuntimeException e)
		{
			requestNotStarted(e);
		}
	}

	private void onVerified(int gen, VerifyResult result)
	{
		if (closed || gen != generation)
		{
			return;
		}
		busy = false;
		verifying = false;
		call = null;
		manualRunning = false;
		switch (result.getOutcome())
		{
			case OK:
				connection.verified(clock.instant(), result);
				checkWanted = false;
				if (stopReason != null)
				{
					log.debug("Connection test succeeded; sending resumes");
				}
				// Only a "Test connection" runs while stopped; its success resumes sending.
				stopReason = null;
				stopDetail = null;
				clearRetry();
				backoff.reset();
				storeVerified(result);
				if (contract == Contract.OK)
				{
					trySend(true);
				}
				break;
			case UNAUTHORIZED:
				checkWanted = false;
				stop(SenderStatus.StopReason.UNAUTHORIZED, result.getMessage());
				break;
			case NOT_FOUND:
				checkWanted = false;
				stop(SenderStatus.StopReason.NOT_FOUND, result.getMessage());
				break;
			case NOT_CONFIGURED:
			case INVALID_URL:
			case INVALID_KEY:
				// Shown as "not configured"; checked again when the config changes.
				break;
			default:
				connection.failure(result.getMessage(), result.getOutcome() == VerifyResult.Outcome.RATE_LIMITED);
				if (stopReason == null)
				{
					// Checked again after the backoff, also with an empty queue.
					checkWanted = true;
					scheduleRetry(result.getMessage(), result.getRetryAfter());
				}
				break;
		}
		publish();
	}

	/** A "Test connection" pressed while a batch was in flight runs now. */
	private void runPendingTest()
	{
		if (manualWanted)
		{
			trySend(true);
		}
	}

	private void storeVerified(VerifyResult result)
	{
		if (result.getResponse() == null)
		{
			return;
		}
		contract = result.isContractTooOld() ? Contract.TOO_OLD : Contract.OK;
		serverContract = result.getResponse().getContractVersion().toString();
		notifyContract(result.getResponse().getContractVersion());
		heldRecheckAt = clock.instant().plus(HELD_RECHECK);
		cancel(heldFuture);
		heldFuture = null;
		if (contract == Contract.TOO_OLD)
		{
			log.debug("Server contract {} is too old; holding the queue", serverContract);
			heldFuture = executor.schedule(() -> safely(() ->
			{
				heldFuture = null;
				trySend(false);
				publish();
			}), HELD_RECHECK.toMillis(), TimeUnit.MILLISECONDS);
		}
	}

	private void notifyContract(@Nullable SemVer version)
	{
		try
		{
			contractListener.accept(version);
		}
		catch (RuntimeException e)
		{
			// Icons must never get in the way of events.
			log.warn("Contract listener failed", e);
		}
	}

	private void startIngest(List<QueuedEvent> batch)
	{
		String body = IngestClient.body(batch);
		// Events already queued but not in this batch go right after it.
		int backlog = queue.size() - batch.size();
		int gen = generation;
		busy = true;
		syncAgain = false;
		publish();
		try
		{
			call = ingest.send(settings.url(), settings.getApiKey(), body,
				result -> post(() -> onIngested(gen, batch, backlog, result)));
		}
		catch (RuntimeException e)
		{
			requestNotStarted(e);
		}
	}

	private void requestNotStarted(RuntimeException e)
	{
		log.warn("Could not start a request", e);
		busy = false;
		verifying = false;
		manualRunning = false;
		call = null;
		scheduleRetry("Could not start a request (" + e.getClass().getSimpleName() + ").", null);
		publish();
	}

	private void onIngested(int gen, List<QueuedEvent> batch, int backlog, IngestResult result)
	{
		if (closed)
		{
			return;
		}
		boolean stale = gen != generation;
		if (!stale)
		{
			busy = false;
			call = null;
		}
		if (result.getKind() == IngestResult.Kind.OK)
		{
			// Applied even for an old connection: that server has stored the events.
			boolean progress = confirm(batch, result.getResponse());
			if (!stale)
			{
				connection.success(clock.instant());
				checkWanted = false;
				if (progress)
				{
					backoff.reset();
					clearRetry();
					if (backlog > 0 || (syncAgain && queue.size() > 0))
					{
						// The rest of the queue goes right after, in the same sync.
						trySend(false);
					}
					else
					{
						syncDone();
					}
				}
				else
				{
					scheduleRetry("The server did not confirm any of the events.", null);
				}
				runPendingTest();
			}
			publish();
			return;
		}
		if (stale)
		{
			return;
		}
		if (result.getKind() == IngestResult.Kind.BAD_REQUEST || result.getKind() == IngestResult.Kind.TOO_LARGE)
		{
			// The server checks the key before it reads the body, so these prove the connection works.
			connection.success(clock.instant());
			checkWanted = false;
		}
		else if (result.getKind() == IngestResult.Kind.TEMPORARY)
		{
			Integer code = result.getHttpStatus();
			connection.failure(result.getMessage(), code != null && code == 429);
		}
		switch (result.getKind())
		{
			case BAD_REQUEST:
				log.debug("Server rejected a batch of {} events (HTTP 400); moving it to the error log", batch.size());
				toErrorLog(batch, 400, result.getMessage());
				backoff.reset();
				clearRetry();
				// The rest of the queue still goes in this sync.
				trySend(false);
				break;
			case UNAUTHORIZED:
				stop(SenderStatus.StopReason.UNAUTHORIZED, result.getMessage());
				break;
			case NOT_FOUND:
				stop(SenderStatus.StopReason.NOT_FOUND, result.getMessage());
				break;
			case REDIRECT:
				stop(SenderStatus.StopReason.REDIRECT, result.getMessage());
				break;
			case TOO_LARGE:
				if (batch.size() == 1)
				{
					toErrorLog(batch, 413, "Too large for the server (HTTP 413), even on its own.");
				}
				else
				{
					// Halved again on every 413, down to one event per batch.
					batchEventLimit = Math.max(1, batch.size() / 2);
					log.debug("Batch too large (HTTP 413); now at most {} events per batch", batchEventLimit);
				}
				trySend(true);
				break;
			default:
				scheduleRetry(result.getMessage(), result.getRetryAfter());
				break;
		}
		runPendingTest();
		publish();
	}

	/**
	 * Removes confirmed events and logs rejected ones. Returns true if the
	 * server accounted for at least one event of the batch.
	 */
	private boolean confirm(List<QueuedEvent> batch, IngestResponse response)
	{
		Map<String, QueuedEvent> byId = new HashMap<>();
		for (QueuedEvent event : batch)
		{
			byId.put(lower(event.getEventId()), event);
		}
		Set<String> confirmed = new LinkedHashSet<>();
		List<String> ids = new ArrayList<>(response.getAccepted());
		ids.addAll(response.getDuplicates());
		for (String id : ids)
		{
			if (byId.containsKey(lower(id)))
			{
				confirmed.add(lower(id));
			}
		}
		Set<String> handled = new HashSet<>(confirmed);
		List<RejectedEvent> rejected = new ArrayList<>();
		for (IngestResponse.Rejection r : response.getRejected())
		{
			QueuedEvent event = r.getEventId() != null ? byId.get(lower(r.getEventId())) : null;
			if (event == null && r.getIndex() < batch.size())
			{
				event = batch.get(r.getIndex());
			}
			if (event != null && handled.add(lower(event.getEventId())))
			{
				rejected.add(new RejectedEvent(event, 200, r.getError()));
			}
		}
		if (handled.isEmpty())
		{
			return false;
		}
		try
		{
			queue.remove(confirmed, rejected);
			storageError = null;
		}
		catch (IOException e)
		{
			// They stay queued and are sent again; the server reports them as duplicates.
			storageProblem("Can't update the event queue", e);
		}
		if (!confirmed.isEmpty())
		{
			lastSentAt = clock.instant();
			lastSentCount = confirmed.size();
		}
		if (!rejected.isEmpty())
		{
			log.debug("Server rejected {} event(s); moved to the error log", rejected.size());
		}
		if (handled.size() < batch.size())
		{
			log.debug("{} event(s) missing from the server's answer stay queued", batch.size() - handled.size());
		}
		return true;
	}

	private void toErrorLog(List<QueuedEvent> batch, int status, String error)
	{
		List<RejectedEvent> rejected = new ArrayList<>();
		for (QueuedEvent event : batch)
		{
			rejected.add(new RejectedEvent(event, status, error));
		}
		try
		{
			queue.remove(Collections.emptyList(), rejected);
			storageError = null;
		}
		catch (IOException e)
		{
			storageProblem("Can't write the error log", e);
		}
	}

	/** A trigger: sends the whole queue (after {@code verify} if needed). Ignored while sending is off. */
	private void requestSync(boolean manual)
	{
		if (closed || !settings.isEnabled() || !settings.isConfigured())
		{
			return;
		}
		adoptLeftovers();
		syncWanted = true;
		if (busy && !verifying)
		{
			syncAgain = true;
		}
		trySend(manual);
	}

	/** The last batch of a sync was confirmed. */
	private void syncDone()
	{
		syncWanted = false;
		lastSyncAt = clock.instant();
		armTimer(lastSyncAt.plus(timing.getSyncInterval()));
		try
		{
			syncListener.run();
		}
		catch (RuntimeException e)
		{
			// Icons must never get in the way of events.
			log.warn("Sync listener failed", e);
		}
	}

	/** The timer syncs at {@code at}. */
	private void armTimer(Instant at)
	{
		nextSyncAt = at;
		cancel(syncFuture);
		long delay = Math.max(0, Duration.between(clock.instant(), at).toMillis());
		syncFuture = executor.schedule(() -> safely(() ->
		{
			syncFuture = null;
			onTimer();
			publish();
		}), delay, TimeUnit.MILLISECONDS);
	}

	private void onTimer()
	{
		if (settings.isEnabled() && settings.isConfigured())
		{
			adoptLeftovers();
		}
		if (!queueOpen || queue.size() == 0 || !settings.isEnabled() || !settings.isConfigured())
		{
			// Nothing to send now: start the wait again, without a request.
			armTimer(clock.instant().plus(timing.getSyncInterval()));
			return;
		}
		// A successful sync starts the timer again; until then a failed one is retried with the backoff.
		requestSync(false);
	}

	private void armLogin()
	{
		loginSyncArmed = true;
		cancel(loginTimeoutFuture);
		loginTimeoutFuture = executor.schedule(() -> safely(() ->
		{
			loginTimeoutFuture = null;
			if (loginSyncArmed)
			{
				log.debug("No session start after login; no login sync");
				loginSyncArmed = false;
			}
		}), timing.getLoginSyncTimeout().toMillis(), TimeUnit.MILLISECONDS);
	}

	private void disarmLogin()
	{
		loginSyncArmed = false;
		cancel(loginTimeoutFuture);
		loginTimeoutFuture = null;
	}

	private void stop(SenderStatus.StopReason reason, String detail)
	{
		log.debug("Sending stopped: {}", reason);
		stopReason = reason;
		stopDetail = detail;
		clearRetry();
		backoff.reset();
	}

	private void scheduleRetry(String detail, @Nullable Duration retryAfter)
	{
		Duration wait = backoff.next(retryAfter);
		log.debug("Sending failed, retrying in {} ms (attempt {})", wait.toMillis(), backoff.attempts());
		retryAt = clock.instant().plus(wait);
		retryDetail = detail;
		cancel(retryFuture);
		retryFuture = executor.schedule(() -> safely(() ->
		{
			retryFuture = null;
			retryAt = null;
			trySend(false);
			publish();
		}), wait.toMillis(), TimeUnit.MILLISECONDS);
	}

	private void clearRetry()
	{
		retryAt = null;
		retryDetail = null;
		cancel(retryFuture);
		retryFuture = null;
	}

	private void cancelInFlight()
	{
		generation++;
		busy = false;
		verifying = false;
		// A "Test connection" for the old settings (or while turning sending off) is dropped.
		manualWanted = false;
		manualRunning = false;
		if (call != null)
		{
			call.cancel();
			call = null;
		}
	}

	/** Takes over the queues of clients that are gone, so this sync sends them too. */
	private void adoptLeftovers()
	{
		if (!queueOpen)
		{
			return;
		}
		try
		{
			queue.adoptLeftovers();
		}
		catch (IOException e)
		{
			// This client's own queue is fine; tried again at the next sync.
			log.debug("Could not adopt the queues of other clients", e);
		}
	}

	private void storageProblem(String what, IOException e)
	{
		storageError = what + " (" + e.getClass().getSimpleName()
			+ (e.getMessage() != null ? ": " + e.getMessage() : "") + ").";
		log.warn("{}", what, e);
	}

	private void publish()
	{
		SenderStatus.State state;
		if (!queueOpen)
		{
			state = SenderStatus.State.STARTING;
		}
		else if (!settings.isEnabled())
		{
			state = SenderStatus.State.OFF;
		}
		else if (!settings.isConfigured())
		{
			state = SenderStatus.State.NOT_CONFIGURED;
		}
		else if (stopReason != null)
		{
			state = SenderStatus.State.STOPPED;
		}
		else if (busy)
		{
			state = verifying ? SenderStatus.State.CHECKING : SenderStatus.State.SENDING;
		}
		else if (contract == Contract.TOO_OLD)
		{
			state = SenderStatus.State.HELD;
		}
		else if (retryAt != null)
		{
			state = SenderStatus.State.RETRYING;
		}
		else
		{
			state = SenderStatus.State.IDLE;
		}
		String detail = state == SenderStatus.State.STOPPED ? stopDetail
			: state == SenderStatus.State.RETRYING ? retryDetail : null;
		boolean syncing = settings.isEnabled() && settings.isConfigured();
		SenderStatus next = new SenderStatus(state, queueOpen ? queue.size() + unsaved.size() : unsaved.size(),
			queueOpen ? queue.rejectedCount() : 0, lastSentAt, lastSentCount, lastSyncAt,
			syncing && queueOpen && stopReason == null ? nextSyncAt : null,
			state == SenderStatus.State.RETRYING ? retryAt : null, detail,
			state == SenderStatus.State.STOPPED ? stopReason : null,
			contract == Contract.TOO_OLD ? serverContract : null, storageError,
			connection.snapshot(busy, manualWanted || manualRunning, retryAt));
		if (!next.equals(status))
		{
			status = next;
			listener.accept(next);
		}
	}

	/** Runs a task on the executor. After shutdown, tasks (and late HTTP results) are dropped. */
	private void post(Runnable task)
	{
		try
		{
			executor.execute(() -> safely(task));
		}
		catch (RejectedExecutionException e)
		{
			log.debug("Sender is shut down; task dropped");
		}
	}

	/** An exception must not kill the timer or go unnoticed. */
	private static void safely(Runnable task)
	{
		try
		{
			task.run();
		}
		catch (RuntimeException e)
		{
			log.warn("Unexpected error in the event sender", e);
		}
	}

	private static void cancel(@Nullable Future<?> future)
	{
		if (future != null)
		{
			future.cancel(false);
		}
	}

	private static String lower(String id)
	{
		return id.toLowerCase(Locale.ROOT);
	}
}
