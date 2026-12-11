package com.fireside.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.networknt.schema.JsonSchema;
import com.networknt.schema.ValidationMessage;
import com.fireside.contract.ContractPackage;
import com.fireside.event.AccountType;
import com.fireside.event.Event;
import com.fireside.event.EventJson;
import com.fireside.event.EventType;
import com.fireside.event.Kc;
import com.fireside.event.SessionAfk;
import com.fireside.event.SessionEnd;
import com.fireside.event.SessionStart;
import com.fireside.event.SessionSummary;
import com.fireside.event.UuidV7Generator;
import com.fireside.event.XpSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import net.runelite.api.GameState;
import net.runelite.api.Skill;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SessionTrackerTest
{
	private static final Instant T0 = Instant.parse("2026-11-08T19:00:00Z");
	private static final Duration TICK = Duration.ofMillis(600);
	private static final long ACCOUNT = 1234567890123456789L;

	private final FakeClock clock = new FakeClock(T0);
	private final FakeGame game = new FakeGame();
	private final List<Event> events = new ArrayList<>();
	private Duration threshold = Duration.ofMinutes(5);
	/** Off for the session-only tests; the XP tests turn it on. */
	private boolean xpEnabled;
	private final FakeCheckpoints checkpoints = new FakeCheckpoints();
	private final UuidV7Generator ids = new UuidV7Generator();
	private final SessionTracker tracker = new SessionTracker(game, ids, clock, events::add,
		() -> threshold, () -> xpEnabled, "0.1.0", checkpoints);

	@Before
	public void setUp()
	{
		tracker.setEnabled(true);
	}

	/** Every event the tracker made is valid for the server, and IDs follow creation order. */
	@After
	public void eventsAreValidAndInOrder()
	{
		EventJson json = new EventJson(RuneLiteAPI.GSON);
		JsonSchema envelope = ContractPackage.schema("schema/event.json");
		UUID previous = null;
		for (Event event : events)
		{
			String line = json.toJson(event);
			JsonSchema typeSchema = ContractPackage.schema("schema/events/" + event.getType().wireName() + ".json");
			for (JsonSchema schema : Arrays.asList(envelope, typeSchema))
			{
				Set<ValidationMessage> errors = ContractPackage.validate(schema, line);
				assertTrue(errors + "\n" + line, errors.isEmpty());
			}
			UUID id = UUID.fromString(event.getEventId());
			if (previous != null)
			{
				assertTrue("eventIds strictly increasing", compareUnsigned(previous, id) < 0);
			}
			previous = id;
		}
	}

	@Test
	public void startWaitsForTheAccountHashAndName()
	{
		game.hash = -1;
		game.name = null;
		tracker.onGameState(GameState.LOGGED_IN);
		tick();
		game.hash = ACCOUNT;
		tick();
		assertTrue("No session without a name", events.isEmpty());
		game.name = "Test Main";
		tick();

		assertEquals(types(EventType.SESSION_START), types());
		Event start = events.get(0);
		assertEquals(ACCOUNT, start.getAccountHash());
		assertEquals(new SessionStart("Test Main", AccountType.IRONMAN, 420, Collections.singletonList("MEMBERS"),
			"0.1.0"), start.getPayload());
		assertNotEquals("sessionId is its own UUID", start.getEventId(), start.getSessionId());
	}

	@Test
	public void sessionStartHasTheWorldAndItsTypes()
	{
		game.world = 301;
		game.worldTypes = Collections.emptyList();
		login();
		SessionStart start = (SessionStart) events.get(0).getPayload();
		assertEquals(301, start.getWorld());
		assertEquals("A plain F2P world", Collections.emptyList(), start.getWorldTypes());
		tracker.onGameState(GameState.HOPPING);

		game.world = 420;
		game.worldTypes = Arrays.asList("MEMBERS", "SEASONAL");
		tracker.onGameState(GameState.LOGGED_IN);
		tick();
		SessionStart next = (SessionStart) last().getPayload();
		assertEquals(420, next.getWorld());
		assertEquals(Arrays.asList("MEMBERS", "SEASONAL"), next.getWorldTypes());
	}

	@Test
	public void nothingIsSentWhilePlayingWithoutAfkOrXp()
	{
		login();
		play(Duration.ofMinutes(30));
		assertEquals("No heartbeats", types(EventType.SESSION_START), types());
	}

	@Test
	public void logoutEndsTheSession()
	{
		login();
		play(Duration.ofMinutes(2));
		assertTrue("Caller sends at logout", tracker.onGameState(GameState.LOGIN_SCREEN));

		Event end = last();
		assertEquals(new SessionEnd(SessionEnd.Reason.LOGOUT), end.getPayload());
		assertEquals(clock.instant(), end.getOccurredAt());
		assertSummaryRightBeforeEnd();
		assertSameSession();
		assertEquals(SessionTracker.State.LOGGED_OUT, tracker.state());

		tick();
		assertEquals("Nothing after logout", end, last());
	}

	@Test
	public void hopEndsTheSessionAndStartsANewOneOnTheNewWorld()
	{
		login();
		play(Duration.ofMinutes(2));
		tracker.onGameState(GameState.HOPPING);
		Event end = last();
		assertEquals(new SessionEnd(SessionEnd.Reason.HOP), end.getPayload());
		assertSummaryRightBeforeEnd();

		tracker.onGameState(GameState.LOADING);
		game.world = 302;
		tracker.onGameState(GameState.LOGGED_IN);
		tick();

		Event start = last();
		assertEquals(EventType.SESSION_START, start.getType());
		assertEquals(302, ((SessionStart) start.getPayload()).getWorld());
		assertNotEquals("New session after a hop", end.getSessionId(), start.getSessionId());
		play(Duration.ofSeconds(61));
		assertEquals(start, last());
	}

	@Test
	public void clientClosedEndsTheSession()
	{
		login();
		play(Duration.ofSeconds(90));
		tracker.onClientShutdown();
		assertEquals(new SessionEnd(SessionEnd.Reason.CLIENT_CLOSED), last().getPayload());
		assertSummaryRightBeforeEnd();
		assertSameSession();
	}

	@Test
	public void shortConnectionLossKeepsTheSession()
	{
		login();
		play(Duration.ofSeconds(50));
		tracker.onGameState(GameState.CONNECTION_LOST);
		// No game ticks while the connection is lost.
		clock.advance(Duration.ofSeconds(150));
		tracker.onGameState(GameState.LOADING);
		tracker.onGameState(GameState.LOGGED_IN);
		play(Duration.ofSeconds(61));
		assertEquals(types(EventType.SESSION_START), types());
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertEquals(types(EventType.SESSION_START, EventType.SESSION_SUMMARY, EventType.SESSION_END), types());
		assertSameSession();
	}

	@Test
	public void connectionLossThatEndsAtTheLoginScreenEndsWhenTheConnectionWasLost()
	{
		login();
		play(Duration.ofSeconds(30));
		tracker.onGameState(GameState.CONNECTION_LOST);
		Instant lostAt = clock.instant();
		clock.advance(Duration.ofSeconds(40));
		tracker.onGameState(GameState.LOGIN_SCREEN);

		assertEquals(new SessionEnd(SessionEnd.Reason.LOGOUT), last().getPayload());
		assertEquals(lostAt, last().getOccurredAt());
	}

	@Test
	public void afkPeriodIsSentWhenActivityResumes()
	{
		login();
		play(Duration.ofSeconds(10));
		Instant leftAt = clock.instant();
		game.idleFrom(leftAt);
		play(Duration.ofMinutes(7));
		assertTrue(ofType(EventType.SESSION_AFK).isEmpty());

		game.idleFrom(null);
		tick();
		SessionAfk afk = (SessionAfk) last().getPayload();
		assertEquals(leftAt, afk.getStartedAt());
		assertEquals(clock.instant(), afk.getEndedAt());
		assertSameSession();
	}

	@Test
	public void xpGainsCountAsActivity()
	{
		tracker.onStat("FISHING", 1000, 10);
		login();
		game.idleFrom(clock.instant());
		for (int i = 0; i < 10; i++)
		{
			play(Duration.ofMinutes(1));
			tracker.onStat("FISHING", 1000 + i * 50 + 50, 10);
		}
		play(Duration.ofSeconds(1));
		assertTrue(ofType(EventType.SESSION_AFK).isEmpty());
	}

	@Test
	public void afkAcrossLogoutIsClosedBeforeSessionEnd()
	{
		login();
		Instant leftAt = clock.instant();
		game.idleFrom(leftAt);
		play(Duration.ofMinutes(6));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		Instant logoutAt = clock.instant();

		List<Event> tail = events.subList(events.size() - 3, events.size());
		assertEquals(EventType.SESSION_AFK, tail.get(0).getType());
		assertEquals(EventType.SESSION_SUMMARY, tail.get(1).getType());
		assertEquals(EventType.SESSION_END, tail.get(2).getType());
		assertEquals(new SessionAfk(leftAt, logoutAt), tail.get(0).getPayload());
		assertSameSession();

		// A new login starts fresh: the old idle time does not carry over.
		clock.advance(Duration.ofMinutes(3));
		game.idleFrom(null);
		login();
		play(Duration.ofMinutes(2));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertEquals(1, ofType(EventType.SESSION_AFK).size());
	}

	@Test
	public void afkCrossedBetweenTicksIsClosedAtLogout()
	{
		login();
		Instant leftAt = clock.instant();
		game.idleFrom(leftAt);
		Instant logoutAt = leftAt.plus(Duration.ofMinutes(5));
		play(Duration.ofMinutes(5).minusMillis(300));
		assertFalse("Threshold not reached at the last tick", clock.instant().plus(TICK).isBefore(logoutAt));
		clock.advance(Duration.between(clock.instant(), logoutAt));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertEquals(new SessionAfk(leftAt, logoutAt),
			ofType(EventType.SESSION_AFK).get(0).getPayload());
	}

	@Test
	public void pluginStopSendsSummaryAndPluginStoppedEnd()
	{
		login();
		play(Duration.ofSeconds(30));
		Instant leftAt = clock.instant();
		game.idleFrom(leftAt);
		play(Duration.ofMinutes(6));
		tracker.stop();
		Instant stoppedAt = clock.instant();
		assertEquals(types(EventType.SESSION_START, EventType.SESSION_AFK, EventType.SESSION_SUMMARY,
			EventType.SESSION_END), types());
		assertEquals(new SessionEnd(SessionEnd.Reason.PLUGIN_STOPPED), last().getPayload());
		assertEquals(stoppedAt, last().getOccurredAt());
		SessionSummary summary = summary();
		assertFalse(summary.isRecovered());
		assertEquals(Duration.between(leftAt, stoppedAt).getSeconds(), summary.getAfkSeconds());
		assertSumsToLength(summary);
		assertSameSession();
		assertEquals(SessionTracker.State.LOGGED_OUT, tracker.state());

		tick();
		assertEquals("Nothing after the stop", 4, events.size());
	}

	@Test
	public void sendingOffEndsTheSessionWithPluginStopped()
	{
		login();
		play(Duration.ofMinutes(2));
		tracker.setEnabled(false);
		assertEquals(new SessionEnd(SessionEnd.Reason.PLUGIN_STOPPED), last().getPayload());
		assertSummaryRightBeforeEnd();
	}

	@Test
	public void stopWithoutASessionSendsNothing()
	{
		tracker.stop();
		tracker.onGameState(GameState.LOGGED_IN);
		tracker.stop();
		assertTrue(events.isEmpty());
	}

	@Test
	public void summaryTotalsAddUpToTheSessionLength()
	{
		login();
		Instant start = events.get(0).getOccurredAt();
		play(Duration.ofMinutes(3));
		game.idleFrom(clock.instant());
		play(Duration.ofMinutes(8));
		game.idleFrom(null);
		play(Duration.ofMinutes(4));
		game.idleFrom(clock.instant());
		play(Duration.ofMinutes(6).plusMillis(700));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		Instant end = clock.instant();

		List<Event> afk = ofType(EventType.SESSION_AFK);
		assertEquals(2, afk.size());
		Duration afkTotal = Duration.ZERO;
		for (Event period : afk)
		{
			SessionAfk payload = (SessionAfk) period.getPayload();
			afkTotal = afkTotal.plus(Duration.between(payload.getStartedAt(), payload.getEndedAt()));
		}
		SessionSummary summary = summary();
		assertEquals(start, summary.getStartedAt());
		assertEquals(end, summary.getEndedAt());
		assertEquals("AFK is the sum of the periods", (afkTotal.toMillis() + 500) / 1000, summary.getAfkSeconds());
		assertSumsToLength(summary);
		assertTrue(summary.getActiveSeconds() > 0);
		assertSummaryRightBeforeEnd();
		assertSameSession();
	}

	@Test
	public void shortSessionHasAZeroSummary()
	{
		login();
		tracker.onGameState(GameState.LOGIN_SCREEN);
		SessionSummary summary = summary();
		assertEquals(0, summary.getActiveSeconds());
		assertEquals(0, summary.getAfkSeconds());
	}

	@Test
	public void checkpointAtStartThenEveryMinute()
	{
		login();
		Instant start = events.get(0).getOccurredAt();
		assertEquals("Saved at the start", 1, checkpoints.saved.size());
		SessionCheckpoint first = checkpoints.saved.get(0);
		assertEquals(events.get(0).getSessionId(), first.getSessionId());
		assertEquals(ACCOUNT, first.getAccountHash());
		assertEquals(start, first.getStartedAt());
		assertEquals(start, first.getLastSeenAt());

		play(Duration.ofMinutes(3).plusSeconds(1));
		assertEquals(4, checkpoints.saved.size());
		for (int i = 1; i < 4; i++)
		{
			long sinceStart = Duration.between(start, checkpoints.saved.get(i).getLastSeenAt()).toMillis();
			assertTrue(sinceStart >= i * 60_000L && sinceStart < i * 60_000L + TICK.toMillis());
		}
		assertTrue("Checkpoints are never sent", ofType(EventType.SESSION_SUMMARY).isEmpty());
	}

	@Test
	public void checkpointCountsAnOpenAfkPeriod()
	{
		login();
		play(Duration.ofSeconds(30));
		Instant leftAt = clock.instant();
		game.idleFrom(leftAt);
		play(Duration.ofMinutes(8));
		SessionCheckpoint latest = checkpoints.latest();
		long afk = Duration.between(leftAt, latest.getLastSeenAt()).toMillis();
		assertEquals((afk + 500) / 1000, latest.getAfkSeconds());
		assertEquals(Duration.between(latest.getStartedAt(), latest.getLastSeenAt()).toMillis() / 1000.0,
			latest.getActiveSeconds() + latest.getAfkSeconds(), 0.5);
		assertTrue("Not sent until the period ends", ofType(EventType.SESSION_AFK).isEmpty());
	}

	@Test
	public void everyCleanEndClearsTheCheckpoint()
	{
		login();
		String first = events.get(0).getSessionId();
		tracker.onGameState(GameState.HOPPING);
		tracker.onGameState(GameState.LOGGED_IN);
		tick();
		String second = last().getSessionId();
		tracker.onGameState(GameState.LOGIN_SCREEN);
		login();
		String third = last().getSessionId();
		tracker.onClientShutdown();
		tracker.onGameState(GameState.LOGGED_IN);
		login();
		String fourth = last().getSessionId();
		tracker.stop();
		assertEquals(Arrays.asList(first, second, third, fourth), checkpoints.cleared);
	}

	@Test
	public void noCheckpointWithoutASession()
	{
		tracker.setEnabled(false);
		tracker.onGameState(GameState.LOGGED_IN);
		play(Duration.ofMinutes(3));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertTrue(checkpoints.saved.isEmpty());
		assertTrue(checkpoints.cleared.isEmpty());
	}

	@Test
	public void crashCheckpointGivesARecoveredSummaryAndACrashedEnd()
	{
		login();
		game.idleFrom(clock.instant());
		play(Duration.ofMinutes(9).plusSeconds(10));
		// The client dies here: no end, the checkpoint stays.
		SessionCheckpoint checkpoint = checkpoints.latest();
		String sessionId = events.get(0).getSessionId();

		List<Event> recovered = SessionTracker.recoveredEvents(ids, checkpoint);
		events.addAll(recovered);
		assertEquals(2, recovered.size());
		Event summaryEvent = recovered.get(0);
		Event end = recovered.get(1);
		assertEquals(EventType.SESSION_SUMMARY, summaryEvent.getType());
		assertEquals(new SessionEnd(SessionEnd.Reason.CRASHED), end.getPayload());
		for (Event event : recovered)
		{
			assertEquals(sessionId, event.getSessionId());
			assertEquals(ACCOUNT, event.getAccountHash());
			assertEquals(checkpoint.getLastSeenAt(), event.getOccurredAt());
		}
		SessionSummary summary = (SessionSummary) summaryEvent.getPayload();
		assertTrue(summary.isRecovered());
		assertEquals(checkpoint.getStartedAt(), summary.getStartedAt());
		assertEquals(checkpoint.getLastSeenAt(), summary.getEndedAt());
		assertEquals(checkpoint.getAfkSeconds(), summary.getAfkSeconds());
		assertTrue(summary.getAfkSeconds() > 0);
		assertSumsToLength(summary);
	}

	@Test
	public void nothingIsCollectedWhileSendingIsOff()
	{
		tracker.setEnabled(false);
		tracker.onGameState(GameState.LOGGED_IN);
		play(Duration.ofMinutes(3));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertTrue(events.isEmpty());
	}

	@Test
	public void turningSendingOnMidGameStartsASession()
	{
		tracker.setEnabled(false);
		tracker.onGameState(GameState.LOGGED_IN);
		play(Duration.ofMinutes(1));
		tracker.setEnabled(true);
		tick();
		assertEquals(types(EventType.SESSION_START), types());

		tracker.setEnabled(false);
		play(Duration.ofMinutes(2));
		assertEquals("Off stops the session", types(EventType.SESSION_START, EventType.SESSION_SUMMARY,
			EventType.SESSION_END), types());
	}

	@Test
	public void startUpWhileLoggedIn()
	{
		// The plugin replays the current game state at startup.
		tracker.onGameState(GameState.LOGGED_IN);
		tick();
		assertEquals(types(EventType.SESSION_START), types());
	}

	@Test
	public void unknownAccountTypeIsSentAsNormal()
	{
		assertEquals(AccountType.NORMAL, ClientGameView.accountType(7));
		assertEquals(AccountType.NORMAL, ClientGameView.accountType(-1));
		assertEquals(AccountType.UNRANKED_GROUP_IRONMAN, ClientGameView.accountType(6));
		assertEquals(AccountType.HARDCORE_IRONMAN, ClientGameView.accountType(3));
	}

	@Test
	public void loginSnapshotRightAfterSessionStart()
	{
		xpEnabled = true;
		login();
		assertEquals(types(EventType.SESSION_START, EventType.XP_SNAPSHOT), types());
		XpSnapshot snapshot = (XpSnapshot) last().getPayload();
		assertEquals(XpSnapshot.Reason.LOGIN, snapshot.getReason());
		assertEquals(Skill.values().length, snapshot.getSkills().size());
		assertEquals(new XpSnapshot.SkillXp(1000, 10), snapshot.getSkills().get("SAILING"));
		assertEquals(events.get(0).getOccurredAt(), last().getOccurredAt());
		assertSameSession();
	}

	@Test
	public void loginSnapshotWaitsForTheStats()
	{
		xpEnabled = true;
		game.skills = null;
		login();
		play(Duration.ofSeconds(3));
		assertTrue(ofType(EventType.XP_SNAPSHOT).isEmpty());
		game.skills = allSkills(5000, 20);
		tick();
		tick();
		List<Event> snapshots = ofType(EventType.XP_SNAPSHOT);
		assertEquals(1, snapshots.size());
		XpSnapshot snapshot = (XpSnapshot) snapshots.get(0).getPayload();
		assertEquals(XpSnapshot.Reason.LOGIN, snapshot.getReason());
		assertEquals(new XpSnapshot.SkillXp(5000, 20), snapshot.getSkills().get("ATTACK"));
	}

	@Test
	public void noIntervalSnapshotWithoutXpChange()
	{
		xpEnabled = true;
		login();
		play(Duration.ofMinutes(16));
		assertEquals("Only the login snapshot", 1, ofType(EventType.XP_SNAPSHOT).size());
	}

	@Test
	public void intervalSnapshotEveryFiveMinutesWhenXpChanged()
	{
		xpEnabled = true;
		login();
		Instant loginAt = clock.instant();
		for (int i = 0; i < 20; i++)
		{
			play(Duration.ofSeconds(14));
			game.gainXp("FISHING", 50);
		}
		// 280 s of gains, then nothing until 16 min.
		play(Duration.ofMinutes(16).minus(Duration.between(loginAt, clock.instant())));

		List<Event> snapshots = ofType(EventType.XP_SNAPSHOT);
		assertEquals("Login + one interval (later checks see no change)", 2, snapshots.size());
		Event interval = snapshots.get(1);
		XpSnapshot payload = (XpSnapshot) interval.getPayload();
		assertEquals(XpSnapshot.Reason.INTERVAL, payload.getReason());
		assertEquals(2000, payload.getSkills().get("FISHING").getXp());
		long sinceLogin = Duration.between(loginAt, interval.getOccurredAt()).toMillis();
		assertTrue(sinceLogin >= 300_000 && sinceLogin < 300_000 + TICK.toMillis());
		assertSameSession();
	}

	@Test
	public void logoutSnapshotFromCachedValuesBeforeSessionEnd()
	{
		xpEnabled = true;
		login();
		play(Duration.ofMinutes(1));
		game.gainXp("ATTACK", 500);
		// The client clears its stats at logout.
		game.skills = null;
		tracker.onStat("ATTACK", 0, 0);
		tracker.onGameState(GameState.LOGIN_SCREEN);

		assertEquals(types(EventType.SESSION_START, EventType.XP_SNAPSHOT, EventType.XP_SNAPSHOT,
			EventType.SESSION_SUMMARY, EventType.SESSION_END), types());
		Event logout = events.get(2);
		XpSnapshot payload = (XpSnapshot) logout.getPayload();
		assertEquals(XpSnapshot.Reason.LOGOUT, payload.getReason());
		assertEquals(new XpSnapshot.SkillXp(1500, 10), payload.getSkills().get("ATTACK"));
		assertEquals(Skill.values().length, payload.getSkills().size());
		assertEquals(clock.instant(), logout.getOccurredAt());
		assertSameSession();
	}

	@Test
	public void logoutSnapshotOnHopAndClientClose()
	{
		xpEnabled = true;
		login();
		tracker.onGameState(GameState.HOPPING);
		assertLogoutThenEnd();
		String firstSession = last().getSessionId();

		tracker.onGameState(GameState.LOADING);
		tracker.onGameState(GameState.LOGGED_IN);
		tick();
		Event login = last();
		assertEquals(XpSnapshot.Reason.LOGIN, ((XpSnapshot) login.getPayload()).getReason());
		assertNotEquals(firstSession, login.getSessionId());

		tracker.onClientShutdown();
		assertLogoutThenEnd();
	}

	@Test
	public void logoutAfterConnectionLossIsAtTheLossTime()
	{
		xpEnabled = true;
		login();
		play(Duration.ofSeconds(30));
		tracker.onGameState(GameState.CONNECTION_LOST);
		Instant lostAt = clock.instant();
		clock.advance(Duration.ofSeconds(40));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertLogoutThenEnd();
		assertEquals(lostAt, events.get(events.size() - 3).getOccurredAt());
		assertEquals(lostAt, summary().getEndedAt());
	}

	@Test
	public void afkIsClosedBeforeTheLogoutSnapshot()
	{
		xpEnabled = true;
		login();
		game.idleFrom(clock.instant());
		play(Duration.ofMinutes(6));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		List<EventType> tail = types().subList(events.size() - 4, events.size());
		assertEquals(types(EventType.SESSION_AFK, EventType.XP_SNAPSHOT, EventType.SESSION_SUMMARY,
			EventType.SESSION_END), tail);
	}

	@Test
	public void xpToggleOffSendsNoSnapshotsButXpStillCountsAsActivity()
	{
		login();
		game.idleFrom(clock.instant());
		for (int i = 0; i < 12; i++)
		{
			play(Duration.ofMinutes(1));
			game.gainXp("FISHING", 50);
		}
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertTrue(ofType(EventType.XP_SNAPSHOT).isEmpty());
		assertTrue(ofType(EventType.SESSION_AFK).isEmpty());
		assertEquals(EventType.SESSION_END, last().getType());
	}

	@Test
	public void xpToggledOnMidSessionSendsAnIntervalBaseline()
	{
		login();
		play(Duration.ofMinutes(2));
		xpEnabled = true;
		tick();
		XpSnapshot baseline = (XpSnapshot) last().getPayload();
		assertEquals(XpSnapshot.Reason.INTERVAL, baseline.getReason());

		xpEnabled = false;
		tick();
		game.gainXp("MINING", 100);
		play(Duration.ofMinutes(6));
		tracker.onGameState(GameState.LOGIN_SCREEN);
		assertEquals("No more snapshots once off", 1, ofType(EventType.XP_SNAPSHOT).size());
	}

	@Test
	public void pluginStopSendsNoLogoutSnapshot()
	{
		xpEnabled = true;
		login();
		play(Duration.ofSeconds(30));
		tracker.stop();
		assertEquals(1, ofType(EventType.XP_SNAPSHOT).size());
		assertEquals(XpSnapshot.Reason.LOGIN, ((XpSnapshot) ofType(EventType.XP_SNAPSHOT).get(0).getPayload())
			.getReason());
		assertSummaryRightBeforeEnd();
	}

	@Test
	public void gameEventsGoIntoTheActiveSession()
	{
		Kc kc = Kc.builder().boss("Zulrah").killCount(4).build();
		assertFalse("No session yet", tracker.emitInSession(kc));
		assertTrue(events.isEmpty());

		login();
		play(Duration.ofSeconds(5));
		assertTrue(tracker.emitInSession(kc));
		Event event = events.get(events.size() - 1);
		assertEquals(EventType.KC, event.getType());
		assertEquals(ACCOUNT, event.getAccountHash());
		assertEquals(events.get(0).getSessionId(), event.getSessionId());
		assertEquals(clock.instant(), event.getOccurredAt());

		tracker.setEnabled(false);
		int before = events.size();
		assertFalse("Send data off", tracker.emitInSession(kc));
		assertEquals(before, events.size());
	}

	private void assertLogoutThenEnd()
	{
		Event snapshot = events.get(events.size() - 3);
		assertEquals(EventType.XP_SNAPSHOT, snapshot.getType());
		assertEquals(XpSnapshot.Reason.LOGOUT, ((XpSnapshot) snapshot.getPayload()).getReason());
		assertSummaryRightBeforeEnd();
		assertEquals(snapshot.getSessionId(), last().getSessionId());
	}

	/** The last two events are this session's summary and end, at the same time. */
	private void assertSummaryRightBeforeEnd()
	{
		Event end = last();
		Event summary = events.get(events.size() - 2);
		assertEquals(EventType.SESSION_END, end.getType());
		assertEquals(EventType.SESSION_SUMMARY, summary.getType());
		assertEquals(end.getSessionId(), summary.getSessionId());
		assertEquals(end.getOccurredAt(), summary.getOccurredAt());
		assertEquals(end.getOccurredAt(), ((SessionSummary) summary.getPayload()).getEndedAt());
		assertEquals(1, events.stream().filter(e -> e.getType() == EventType.SESSION_SUMMARY
			&& e.getSessionId().equals(end.getSessionId())).count());
		assertSumsToLength((SessionSummary) summary.getPayload());
	}

	private static void assertSumsToLength(SessionSummary summary)
	{
		long length = (Duration.between(summary.getStartedAt(), summary.getEndedAt()).toMillis() + 500) / 1000;
		assertEquals("active + AFK = length", length, summary.getActiveSeconds() + summary.getAfkSeconds());
	}

	/** The latest session.summary. */
	private SessionSummary summary()
	{
		List<Event> summaries = ofType(EventType.SESSION_SUMMARY);
		return (SessionSummary) summaries.get(summaries.size() - 1).getPayload();
	}

	private static final class FakeCheckpoints implements CheckpointSink
	{
		final List<SessionCheckpoint> saved = new ArrayList<>();
		final List<String> cleared = new ArrayList<>();

		@Override
		public void save(SessionCheckpoint checkpoint)
		{
			saved.add(checkpoint);
		}

		@Override
		public void clear(String sessionId)
		{
			cleared.add(sessionId);
		}

		SessionCheckpoint latest()
		{
			return saved.get(saved.size() - 1);
		}
	}

	private static Map<String, XpSnapshot.SkillXp> allSkills(int xp, int level)
	{
		Map<String, XpSnapshot.SkillXp> skills = new LinkedHashMap<>();
		for (Skill skill : Skill.values())
		{
			skills.put(skill.name(), new XpSnapshot.SkillXp(xp, level));
		}
		return skills;
	}

	private void login()
	{
		tracker.onGameState(GameState.LOGGING_IN);
		tracker.onGameState(GameState.LOADING);
		tracker.onGameState(GameState.LOGGED_IN);
		int before = events.size();
		tick();
		assertEquals(EventType.SESSION_START, events.get(before).getType());
	}

	/** Game ticks for {@code duration}. */
	private void play(Duration duration)
	{
		Instant until = clock.instant().plus(duration);
		while (!clock.instant().plus(TICK).isAfter(until))
		{
			tick();
		}
	}

	private void tick()
	{
		clock.advance(TICK);
		tracker.onTick();
	}

	private Event last()
	{
		return events.get(events.size() - 1);
	}

	private List<Event> ofType(EventType type)
	{
		return events.stream().filter(e -> e.getType() == type).collect(Collectors.toList());
	}

	private List<EventType> types()
	{
		return events.stream().map(Event::getType).collect(Collectors.toList());
	}

	private static List<EventType> types(EventType... types)
	{
		return Arrays.asList(types);
	}

	private void assertSameSession()
	{
		String sessionId = events.get(0).getSessionId();
		for (Event event : events)
		{
			assertEquals(sessionId, event.getSessionId());
		}
	}

	private static int compareUnsigned(UUID a, UUID b)
	{
		int msb = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
		return msb != 0 ? msb : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
	}

	private final class FakeGame implements GameView
	{
		long hash = ACCOUNT;
		@Nullable
		String name = "Test Main";
		int world = 420;
		List<String> worldTypes = Collections.singletonList("MEMBERS");
		/** The game's stats; null while not loaded (like the client before stats arrive). */
		@Nullable
		Map<String, XpSnapshot.SkillXp> skills = allSkills(1000, 10);

		/** A gain, as the client reports it: the game's stats change and StatChanged fires. */
		void gainXp(String skill, int amount)
		{
			XpSnapshot.SkillXp old = skills.get(skill);
			XpSnapshot.SkillXp now = new XpSnapshot.SkillXp(old.getXp() + amount, old.getLevel());
			skills.put(skill, now);
			tracker.onStat(skill, now.getXp(), now.getLevel());
		}
		/** No input since this time; null while the player keeps moving the mouse. */
		@Nullable
		private Instant idleSince;

		void idleFrom(@Nullable Instant since)
		{
			idleSince = since;
		}

		@Override
		public long accountHash()
		{
			return hash;
		}

		@Nullable
		@Override
		public String displayName()
		{
			return name;
		}

		@Override
		public AccountType accountType()
		{
			return AccountType.IRONMAN;
		}

		@Override
		public int world()
		{
			return world;
		}

		@Override
		public int idleTicks()
		{
			if (idleSince == null)
			{
				return 0;
			}
			return (int) (Duration.between(idleSince, clock.instant()).toMillis()
				/ AfkDetector.CLIENT_TICK.toMillis());
		}

		@Override
		public List<String> worldTypes()
		{
			return worldTypes;
		}

		@Nullable
		@Override
		public Map<String, XpSnapshot.SkillXp> skills()
		{
			return skills == null ? null : new LinkedHashMap<>(skills);
		}
	}

	@Test
	public void aReservedEnvelopeKeepsItsIdAndTime()
	{
		assertEquals(null, tracker.reserveInSession());
		tracker.onGameState(GameState.LOGGED_IN);
		tracker.onTick();
		Event.Reserved reserved = tracker.reserveInSession();
		clock.advance(TICK);
		tracker.emitInSession(Kc.builder().boss("Zulrah").killCount(1).build());
		Event later = events.get(events.size() - 1);
		Event event = reserved.with(Kc.builder().boss("Vorkath").killCount(2).build());
		assertEquals(later.getOccurredAt().minus(TICK), event.getOccurredAt());
		assertEquals(later.getSessionId(), event.getSessionId());
		assertEquals(ACCOUNT, event.getAccountHash());
		assertTrue(compareUnsigned(UUID.fromString(event.getEventId()), UUID.fromString(later.getEventId())) < 0);
	}
}
