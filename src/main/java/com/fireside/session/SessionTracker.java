package com.fireside.session;

import com.fireside.event.Event;
import com.fireside.event.EventPayload;
import com.fireside.event.SessionAfk;
import com.fireside.event.SessionEnd;
import com.fireside.event.SessionStart;
import com.fireside.event.SessionSummary;
import com.fireside.event.UuidV7Generator;
import com.fireside.event.XpSnapshot;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GameState;

/**
 * Session state machine: {@code session.start}, {@code session.afk},
 * {@code session.summary}, {@code session.end} and the session's
 * {@code xp.snapshot}s ({@code login}, {@code interval}, {@code logout}).
 * <p>
 * Every event is created (and gets its ID) when it happens, in game order,
 * so {@code session.end} always sorts before the next {@code session.start}.
 * Every session ends with {@code session.summary} (active and AFK time)
 * immediately followed by {@code session.end}. While a session runs, a crash
 * checkpoint is handed to the {@link CheckpointSink} at the start and then
 * every {@link #CHECKPOINT_INTERVAL}; a clean end clears it.
 * <p>
 * Called on the client thread, except {@link #onClientShutdown()}, which
 * only uses cached values. All methods are synchronized for that reason.
 */
@Slf4j
public class SessionTracker
{
	/** How often the running session's crash checkpoint is written (locally, never sent). */
	public static final Duration CHECKPOINT_INTERVAL = Duration.ofMinutes(1);
	/** How often an {@code interval} snapshot is considered; only sent if XP changed. */
	public static final Duration XP_SNAPSHOT_INTERVAL = Duration.ofMinutes(5);

	enum State
	{
		/** No session, waiting for {@code LOGGED_IN}. */
		LOGGED_OUT,
		/** Logged in, waiting for the account hash and name. */
		PENDING_START,
		ACTIVE,
	}

	private final GameView game;
	private final UuidV7Generator ids;
	private final Clock clock;
	private final Consumer<Event> sink;
	private final Supplier<Duration> afkThreshold;
	/** The "XP" toggle. */
	private final BooleanSupplier xpEnabled;
	private final String pluginVersion;
	private final CheckpointSink checkpoints;
	private final XpGainTracker xp = new XpGainTracker();
	private final XpSnapshots xpSnapshots = new XpSnapshots();

	/** Collect sessions at all (the "Send data" toggle). */
	private boolean enabled;
	/** The game is logged in (also while loading or reconnecting). */
	private boolean inGame;
	private State state = State.LOGGED_OUT;

	// Set while ACTIVE.
	private long accountHash = Event.NO_ACCOUNT;
	@Nullable
	private String sessionId;
	@Nullable
	private Instant startedAt;
	/** Total of the session's {@code session.afk} periods so far. */
	private Duration afkTotal = Duration.ZERO;
	@Nullable
	private Instant nextCheckpoint;
	@Nullable
	private AfkDetector afk;
	/** When the connection was lost, until it recovers. A logout after it ends the session then. */
	@Nullable
	private Instant connectionLostAt;
	/** The session's first snapshot is the {@code login} one (false once sent, or once XP was off). */
	private boolean loginSnapshotPending;
	/** Next {@code interval} check; set once the session's first snapshot is sent. */
	@Nullable
	private Instant nextXpCheck;

	public SessionTracker(GameView game, UuidV7Generator ids, Clock clock, Consumer<Event> sink,
		Supplier<Duration> afkThreshold, BooleanSupplier xpEnabled, String pluginVersion, CheckpointSink checkpoints)
	{
		this.game = game;
		this.ids = ids;
		this.clock = clock;
		this.sink = sink;
		this.afkThreshold = afkThreshold;
		this.xpEnabled = xpEnabled;
		this.pluginVersion = pluginVersion;
		this.checkpoints = checkpoints;
	}

	/** The "Send data" toggle. Off behaves like {@link #stop()}; on starts a session if logged in. */
	public synchronized void setEnabled(boolean enabled)
	{
		if (this.enabled == enabled)
		{
			return;
		}
		if (!enabled)
		{
			stop();
		}
		this.enabled = enabled;
		if (enabled && inGame && state == State.LOGGED_OUT)
		{
			state = State.PENDING_START;
		}
	}

	/**
	 * @return true if a session ended because the player logged out (the
	 *     caller then asks the sender to send)
	 */
	public synchronized boolean onGameState(GameState gameState)
	{
		switch (gameState)
		{
			case LOGGED_IN:
				inGame = true;
				connectionLostAt = null;
				if (enabled && state == State.LOGGED_OUT)
				{
					state = State.PENDING_START;
				}
				return false;
			case CONNECTION_LOST:
				if (connectionLostAt == null)
				{
					connectionLostAt = clock.instant();
				}
				return false;
			case HOPPING:
				inGame = false;
				connectionLostAt = null;
				// The next LOGGED_IN starts a new session on the new world.
				end(SessionEnd.Reason.HOP, clock.instant(), true);
				return false;
			case LOGIN_SCREEN:
			case LOGIN_SCREEN_AUTHENTICATOR:
			{
				Instant at = connectionLostAt != null ? connectionLostAt : clock.instant();
				inGame = false;
				connectionLostAt = null;
				// The logout snapshot is built from the cache first; the stats may be cleared by now.
				boolean ended = end(SessionEnd.Reason.LOGOUT, at, true);
				xp.reset();
				xpSnapshots.reset();
				return ended;
			}
			default:
				return false;
		}
	}

	/** Every game tick. */
	public synchronized void onTick()
	{
		if (!enabled)
		{
			return;
		}
		Instant now = clock.instant();
		if (state == State.PENDING_START)
		{
			tryStart(now);
			return;
		}
		if (state != State.ACTIVE)
		{
			return;
		}
		SessionAfk period = afk.onTick(now, game.idleTicks(), afkThreshold.get());
		if (period != null)
		{
			emitAfk(now, period);
		}
		if (!now.isBefore(nextCheckpoint))
		{
			saveCheckpoint(now);
		}
		xpTick(now);
	}

	/**
	 * A skill's XP and real level from {@code StatChanged}. Gains count as
	 * activity for AFK (also with the XP toggle off) and update the cache the
	 * {@code logout} snapshot is built from.
	 */
	public synchronized void onStat(String skill, int xpValue, int level)
	{
		xpSnapshots.onStat(skill, xpValue, level);
		if (xp.onXp(skill, xpValue) && state == State.ACTIVE)
		{
			afk.onXpGain(clock.instant());
		}
	}

	/** {@code ClientShutdown}: ends the session from cached values. */
	public synchronized void onClientShutdown()
	{
		end(SessionEnd.Reason.CLIENT_CLOSED, clock.instant(), true);
		inGame = false;
	}

	/**
	 * The plugin stops (or sending is turned off) while the game goes on:
	 * an open AFK period, {@code session.summary} and
	 * {@code session.end} ({@code plugin_stopped}). No {@code logout} XP
	 * snapshot, since the player did not log out; the next session's
	 * {@code login} snapshot catches up.
	 */
	public synchronized void stop()
	{
		end(SessionEnd.Reason.PLUGIN_STOPPED, clock.instant(), false);
	}

	/**
	 * The events that close a session the client never ended (a crash), from
	 * its checkpoint: {@code session.summary} ({@code recovered}) and
	 * {@code session.end} ({@code crashed}), both at the checkpoint's
	 * {@code lastSeenAt}, in the crashed session. Their IDs are new; the
	 * server orders by {@code occurredAt} first.
	 */
	public static List<Event> recoveredEvents(UuidV7Generator ids, SessionCheckpoint checkpoint)
	{
		Instant at = checkpoint.getLastSeenAt();
		return Arrays.asList(
			Event.create(ids, checkpoint.getAccountHash(), at, checkpoint.getSessionId(),
				checkpoint.recoveredSummary()),
			Event.create(ids, checkpoint.getAccountHash(), at, checkpoint.getSessionId(),
				new SessionEnd(SessionEnd.Reason.CRASHED)));
	}

	/**
	 * A game event (loot, kill count) in the current session, created now.
	 *
	 * @return false if there is no active session (not logged in yet, or
	 *     "Send data" is off); the event is then dropped
	 */
	public synchronized boolean emitInSession(EventPayload payload)
	{
		Event event = createInSession(payload);
		if (event == null)
		{
			return false;
		}
		sink.accept(event);
		return true;
	}

	/**
	 * An event in the current session, created now (its ID in game order),
	 * but not queued: for snapshots that are held and queued later.
	 *
	 * @return null if there is no active session
	 */
	@Nullable
	public synchronized Event createInSession(EventPayload payload)
	{
		if (!enabled || state != State.ACTIVE)
		{
			return null;
		}
		return Event.create(ids, accountHash, clock.instant(), sessionId, payload);
	}

	/**
	 * The envelope of an event in the current session, created now (its ID
	 * and time in game order): for an event whose payload is known a little
	 * later.
	 *
	 * @return null if there is no active session
	 */
	@Nullable
	public synchronized Event.Reserved reserveInSession()
	{
		if (!enabled || state != State.ACTIVE)
		{
			return null;
		}
		return Event.reserve(ids, accountHash, clock.instant(), sessionId);
	}

	/** A session is running: {@link #createInSession} would make an event. */
	public synchronized boolean isActive()
	{
		return enabled && state == State.ACTIVE;
	}

	synchronized State state()
	{
		return state;
	}

	private void tryStart(Instant now)
	{
		long hash = game.accountHash();
		String name = game.displayName();
		if (hash == Event.NO_ACCOUNT || name == null || name.isEmpty())
		{
			return;
		}
		accountHash = hash;
		sessionId = ids.next();
		emit(now, new SessionStart(name, game.accountType(), game.world(), game.worldTypes(), pluginVersion));
		afk = new AfkDetector(now);
		startedAt = now;
		afkTotal = Duration.ZERO;
		state = State.ACTIVE;
		saveCheckpoint(now);
		loginSnapshotPending = true;
		log.debug("Session started");
		// Right after session.start if the stats are already loaded.
		xpTick(now);
	}

	/** XP snapshots while ACTIVE: the session's first one as soon as the stats are loaded, then interval checks. */
	private void xpTick(Instant now)
	{
		if (!xpEnabled.getAsBoolean())
		{
			// Turned on later, the first snapshot is an interval baseline, not a login.
			loginSnapshotPending = false;
			xpSnapshots.endSession();
			nextXpCheck = null;
			return;
		}
		if (!xpSnapshots.hasBaseline())
		{
			Map<String, XpSnapshot.SkillXp> skills = game.skills();
			if (skills == null)
			{
				return;
			}
			xpSnapshots.seed(skills);
			emit(now, xpSnapshots.snapshot(loginSnapshotPending ? XpSnapshot.Reason.LOGIN : XpSnapshot.Reason.INTERVAL));
			loginSnapshotPending = false;
			nextXpCheck = now.plus(XP_SNAPSHOT_INTERVAL);
			return;
		}
		if (now.isBefore(nextXpCheck))
		{
			return;
		}
		if (xpSnapshots.changedSinceLastSnapshot())
		{
			emit(now, xpSnapshots.snapshot(XpSnapshot.Reason.INTERVAL));
		}
		nextXpCheck = nextXpCheck.plus(XP_SNAPSHOT_INTERVAL);
		if (!nextXpCheck.isAfter(now))
		{
			nextXpCheck = now.plus(XP_SNAPSHOT_INTERVAL);
		}
	}

	/**
	 * In order, all at {@code at}: the open AFK period, the {@code logout}
	 * XP snapshot (if {@code logoutSnapshot}), {@code session.summary} and
	 * {@code session.end}. Then the checkpoint is cleared.
	 *
	 * @return true if an active session was ended
	 */
	private boolean end(SessionEnd.Reason reason, Instant at, boolean logoutSnapshot)
	{
		if (state != State.ACTIVE)
		{
			clearSession();
			return false;
		}
		if (at.isBefore(startedAt))
		{
			at = startedAt;
		}
		SessionAfk period = afk.close(at, afkThreshold.get());
		if (period != null)
		{
			emitAfk(at, period);
		}
		if (logoutSnapshot && xpEnabled.getAsBoolean() && xpSnapshots.hasBaseline())
		{
			// From the cache only: safe at ClientShutdown and after the client cleared its stats.
			emit(at, xpSnapshots.snapshot(XpSnapshot.Reason.LOGOUT));
		}
		emit(at, SessionSummary.of(startedAt, at, afkTotal, false));
		emit(at, new SessionEnd(reason));
		checkpoints.clear(sessionId);
		log.debug("Session ended ({})", reason);
		clearSession();
		return true;
	}

	private void emitAfk(Instant at, SessionAfk period)
	{
		afkTotal = afkTotal.plus(Duration.between(period.getStartedAt(), period.getEndedAt()));
		emit(at, period);
	}

	/** The totals as of {@code now}, with an open AFK period counted up to {@code now}. */
	private void saveCheckpoint(Instant now)
	{
		Duration afkNow = afkTotal;
		SessionAfk open = afk.openPeriod(now, afkThreshold.get());
		if (open != null)
		{
			afkNow = afkNow.plus(Duration.between(open.getStartedAt(), open.getEndedAt()));
		}
		checkpoints.save(SessionCheckpoint.of(sessionId, accountHash, SessionSummary.of(startedAt, now, afkNow,
			false)));
		nextCheckpoint = now.plus(CHECKPOINT_INTERVAL);
	}

	private void clearSession()
	{
		state = State.LOGGED_OUT;
		accountHash = Event.NO_ACCOUNT;
		sessionId = null;
		startedAt = null;
		afkTotal = Duration.ZERO;
		nextCheckpoint = null;
		afk = null;
		loginSnapshotPending = false;
		nextXpCheck = null;
		xpSnapshots.endSession();
	}

	private void emit(Instant at, EventPayload payload)
	{
		sink.accept(Event.create(ids, accountHash, at, sessionId, payload));
	}
}
