package com.fireside.bank;

import static com.fireside.bank.BankSnapshotsTest.slot;
import static com.fireside.bank.BankSnapshotsTest.tabs;
import static com.fireside.bank.FakeBankItems.AGS;
import static com.fireside.bank.FakeBankItems.SHARKS;
import static com.fireside.bank.FakeBankItems.SUPER_COMBAT_1;
import static com.fireside.bank.FakeBankItems.SUPER_COMBAT_2;
import static com.fireside.bank.FakeBankItems.SUPER_COMBAT_3;
import static com.fireside.bank.FakeBankItems.SUPER_COMBAT_4;
import static com.fireside.bank.FakeBankItems.WHIP;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fireside.FiresideConfig;
import com.fireside.event.BankSnapshot;
import com.fireside.event.Event;
import com.fireside.event.EventPayload;
import com.fireside.event.EventType;
import com.fireside.event.PotionStorageSnapshot;
import com.fireside.event.SessionEnd;
import com.fireside.event.UuidV7Generator;
import com.fireside.net.SemVer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import net.runelite.api.gameval.ItemID;
import org.junit.Before;
import org.junit.Test;

/** Change detection, logout and hop queuing, the hourly hop limit and old servers, with fakes for the game and the config. */
public class BankTrackerTest
{
	private static final long ACCOUNT = 1234567890123456789L;
	private static final long OTHER_ACCOUNT = 42L;
	private static final String PROFILE = "rsprofile.abc";
	private static final String OTHER_PROFILE = "rsprofile.def";
	private static final Instant START = Instant.parse("2026-11-15T18:00:00.000Z");

	private static final class MovingClock extends Clock
	{
		Instant now = START;

		void advance(Duration d)
		{
			now = now.plus(d);
		}

		@Override
		public Instant instant()
		{
			return now;
		}

		@Override
		public ZoneId getZone()
		{
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone)
		{
			return this;
		}
	}

	/** The game as the tracker reads it. */
	private static final class FakeView implements BankView
	{
		boolean loggedIn = true;
		boolean standard = true;
		@Nullable
		List<Slot> bank = new ArrayList<>(Arrays.asList(slot(WHIP, 1), slot(AGS, 1)));
		int[] tabs = tabs(1);
		List<Slot> inventory = new ArrayList<>();
		List<RawPotion> potions = new ArrayList<>(Collections.singletonList(
			new RawPotion(new int[]{SUPER_COMBAT_1, SUPER_COMBAT_2, SUPER_COMBAT_3, SUPER_COMBAT_4}, 40)));

		@Override
		public boolean loggedIn()
		{
			return loggedIn;
		}

		@Override
		public boolean standardWorld()
		{
			return standard;
		}

		@Nullable
		@Override
		public List<Slot> bank()
		{
			return bank;
		}

		@Override
		public int[] tabSizes()
		{
			return tabs;
		}

		@Override
		public List<Slot> inventory()
		{
			return inventory;
		}

		@Override
		public Map<String, Slot> equipment()
		{
			return new LinkedHashMap<>();
		}

		@Override
		public List<RawPotion> potionStorage()
		{
			return potions;
		}

		@Override
		public int potionStorageVials()
		{
			return 0;
		}
	}

	/** RS profile config: profile → key → hash. Survives a "restart" (a new tracker). */
	private static final class MapStore implements HashStore
	{
		final Map<String, Map<String, String>> profiles = new HashMap<>();
		String current = PROFILE;

		@Nullable
		@Override
		public String currentProfile()
		{
			return current;
		}

		@Nullable
		@Override
		public String get(String profile, String key)
		{
			return profiles.getOrDefault(profile, Collections.emptyMap()).get(key);
		}

		@Override
		public void set(String profile, String key, String hash)
		{
			profiles.computeIfAbsent(profile, p -> new HashMap<>()).put(key, hash);
		}

		@Override
		public void clearAll(String key)
		{
			for (Map<String, String> values : profiles.values())
			{
				values.remove(key);
			}
		}
	}

	private final MovingClock clock = new MovingClock();
	private final UuidV7Generator ids = new UuidV7Generator();
	private final FakeView view = new FakeView();
	private final MapStore store = new MapStore();
	private final List<Event> queued = new ArrayList<>();
	private final List<String> statuses = new ArrayList<>();
	private String sessionId = ids.next();
	private boolean enabled = true;
	private boolean inSession = true;
	private long account = ACCOUNT;
	private BankTracker tracker;

	@Before
	public void setUp()
	{
		tracker = newTracker();
	}

	private BankTracker newTracker()
	{
		return new BankTracker(view, new BankSnapshots(new FakeBankItems()), store, this::create, queued::add,
			clock, () -> enabled, statuses::add);
	}

	@Nullable
	private Event create(EventPayload payload)
	{
		return inSession ? Event.create(ids, account, clock.instant(), sessionId, payload) : null;
	}

	private List<Event> banks()
	{
		return queued.stream().filter(e -> e.getType() == EventType.BANK_SNAPSHOT).collect(Collectors.toList());
	}

	private List<Event> potionEvents()
	{
		return queued.stream().filter(e -> e.getType() == EventType.POTION_STORAGE_SNAPSHOT)
			.collect(Collectors.toList());
	}

	private static BankSnapshot bankOf(Event event)
	{
		return (BankSnapshot) event.getPayload();
	}

	private void deposit(int itemId, int quantity)
	{
		view.bank.add(slot(itemId, quantity));
	}

	private void later(Duration after)
	{
		clock.advance(after);
	}

	private String storedTime()
	{
		return String.valueOf(clock.instant().toEpochMilli());
	}

	@Test
	public void nothingIsQueuedOnBankClose()
	{
		tracker.onBankClosed();
		later(Duration.ofMinutes(1));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		later(Duration.ofMinutes(20));
		tracker.onBankClosed();
		assertTrue(queued.isEmpty());
		assertNull(store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));
		assertNull(store.get(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY));
	}

	@Test
	public void logoutQueuesTheLatestSnapshotOnly()
	{
		tracker.onBankClosed();
		later(Duration.ofMinutes(2));
		deposit(SHARKS, 10);
		view.potions = new ArrayList<>(Collections.singletonList(new BankView.RawPotion(
			new int[]{SUPER_COMBAT_1, SUPER_COMBAT_2, SUPER_COMBAT_3, SUPER_COMBAT_4}, 36)));
		tracker.onBankClosed();
		Instant read = clock.instant();
		later(Duration.ofMinutes(5));
		tracker.queueLatest();

		assertEquals(1, banks().size());
		assertEquals(1, potionEvents().size());
		Event bank = banks().get(0);
		assertEquals("the last read", 3, bankOf(bank).getItems().size());
		assertEquals("the read's time, not the logout's", read, bank.getOccurredAt());
		assertEquals(36, ((PotionStorageSnapshot) potionEvents().get(0).getPayload()).getPotions().get(0)
			.getDoses());
		assertEquals(bankOf(bank).getContentHash(), store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));
		assertEquals(storedTime(), store.get(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY));
		assertEquals(storedTime(), store.get(PROFILE, FiresideConfig.POTION_STORAGE_QUEUED_AT_KEY));

		tracker.queueLatest();
		assertEquals("queued once", 1, banks().size());
	}

	@Test
	public void logoutQueuesTheReadBeforeSessionEnd()
	{
		tracker.onBankClosed();
		Instant read = clock.instant();
		later(Duration.ofMinutes(10));

		// FiresidePlugin queues the bank before SessionTracker emits session.end into the same sink.
		tracker.queueLatest();
		queued.add(create(new SessionEnd(SessionEnd.Reason.LOGOUT)));

		Event bank = banks().get(0);
		Event end = queued.get(queued.size() - 1);
		assertEquals(EventType.SESSION_END, end.getType());
		assertTrue("bank before session.end", queued.indexOf(bank) < queued.indexOf(end));
		assertEquals("occurredAt is the read", read, bank.getOccurredAt());
		assertTrue("ID from the read, before session.end's", bank.getEventId().compareTo(end.getEventId()) < 0);
		assertEquals(sessionId, bank.getSessionId());
	}

	@Test
	public void hopQueuesAtMostOncePerHour()
	{
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(1, banks().size());

		later(Duration.ofMinutes(30));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals("30 minutes", 1, banks().size());

		later(Duration.ofMinutes(29));
		deposit(SHARKS, 5);
		tracker.onBankClosed();
		Instant read = clock.instant();
		tracker.onHop();
		assertEquals("59 minutes", 1, banks().size());

		later(Duration.ofMinutes(1));
		tracker.onHop();
		assertEquals("an hour", 2, banks().size());
		assertEquals("the latest read", 4, bankOf(banks().get(1)).getItems().size());
		assertEquals(read, banks().get(1).getOccurredAt());
	}

	@Test
	public void theHopLimitHoldsAcrossARestart()
	{
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(1, banks().size());

		// New client run: new tracker, same RS profile config.
		tracker = newTracker();
		later(Duration.ofMinutes(10));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(1, banks().size());

		tracker.queueLatest();
		assertEquals("logout ignores the hour", 2, banks().size());
	}

	@Test
	public void aLogoutCountsForTheHopLimit()
	{
		tracker.onBankClosed();
		tracker.queueLatest();
		later(Duration.ofMinutes(20));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(1, banks().size());
		later(Duration.ofMinutes(40));
		tracker.onHop();
		assertEquals(2, banks().size());
	}

	@Test
	public void anUnchangedBankIsNotSent()
	{
		tracker.onBankClosed();
		tracker.queueLatest();
		queued.clear();

		tracker.onBankClosed();
		tracker.queueLatest();
		assertTrue(queued.isEmpty());

		// New client run, hours later: same bank.
		tracker = newTracker();
		later(Duration.ofHours(2));
		tracker.onBankClosed();
		tracker.onHop();
		tracker.queueLatest();
		assertTrue(queued.isEmpty());

		// A change, then back to what the server has.
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		view.bank.remove(view.bank.size() - 1);
		tracker.onBankClosed();
		tracker.queueLatest();
		assertTrue("the server already has this bank", queued.isEmpty());
	}

	@Test
	public void aHeldReadFromAnEndedSessionIsQueuedAsItIs()
	{
		tracker.onBankClosed();
		tracker.queueLatest();
		later(Duration.ofMinutes(10));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		Instant read = clock.instant();
		String readSession = sessionId;

		// A hop too soon: held into the next session.
		tracker.onHop();
		sessionId = ids.next();
		later(Duration.ofHours(1));
		tracker.onHop();

		assertEquals(2, banks().size());
		assertEquals(readSession, banks().get(1).getSessionId());
		assertEquals(read, banks().get(1).getOccurredAt());
	}

	@Test
	public void theHashAndTimeGoOnTheProfileOfTheRead()
	{
		tracker.onBankClosed();
		// RuneLite may switch or clear the RS profile during logout, before the bank is queued.
		store.current = null;
		tracker.queueLatest();
		assertEquals(bankOf(banks().get(0)).getContentHash(), store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));
		assertEquals(storedTime(), store.get(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY));
	}

	@Test
	public void anotherAccountHasItsOwnHashAndTime()
	{
		tracker.onBankClosed();
		tracker.onHop();
		store.current = OTHER_PROFILE;
		account = OTHER_ACCOUNT;
		later(Duration.ofMinutes(1));
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals("same content, other account: sent at once", 2, banks().size());
		assertEquals(OTHER_ACCOUNT, banks().get(1).getAccountHash());
	}

	@Test
	public void aReadForAnotherAccountQueuesTheHeldOneFirst()
	{
		tracker.onBankClosed();
		store.current = OTHER_PROFILE;
		account = OTHER_ACCOUNT;
		later(Duration.ofMinutes(1));
		tracker.onBankClosed();
		assertEquals(1, banks().size());
		assertEquals(ACCOUNT, banks().get(0).getAccountHash());
		tracker.queueLatest();
		assertEquals(2, banks().size());
		assertEquals(OTHER_ACCOUNT, banks().get(1).getAccountHash());
	}

	@Test
	public void turningBankOffDropsTheHeldSnapshot()
	{
		tracker.onBankClosed();
		enabled = false;
		tracker.onSettingsChanged();
		tracker.queueLatest();
		assertTrue(queued.isEmpty());

		enabled = true;
		tracker.onBankClosed();
		tracker.queueLatest();
		assertEquals(1, banks().size());
	}

	@Test
	public void nothingIsReadOffStandardWorldsWhileLoggedOutWithoutABankOrSession()
	{
		view.standard = false;
		tracker.onBankClosed();
		view.standard = true;
		view.loggedIn = false;
		tracker.onBankClosed();
		view.loggedIn = true;
		List<BankView.Slot> bank = view.bank;
		view.bank = null;
		tracker.onBankClosed();
		view.bank = bank;
		store.current = null;
		tracker.onBankClosed();
		store.current = PROFILE;
		inSession = false;
		tracker.onBankClosed();
		inSession = true;
		tracker.queueLatest();
		assertTrue(queued.isEmpty());
		assertNull("no hash for what was not queued", store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));

		tracker.onBankClosed();
		tracker.queueLatest();
		assertEquals(1, banks().size());
	}

	@Test
	public void potionStorageHasItsOwnHashAndTime()
	{
		tracker.onBankClosed();
		tracker.queueLatest();
		later(Duration.ofHours(2));
		view.potions = new ArrayList<>(Collections.singletonList(new BankView.RawPotion(
			new int[]{SUPER_COMBAT_1, SUPER_COMBAT_2, SUPER_COMBAT_3, SUPER_COMBAT_4}, 36)));
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals("bank unchanged", 1, banks().size());
		assertEquals(2, potionEvents().size());
		assertEquals(36, ((PotionStorageSnapshot) potionEvents().get(1).getPayload()).getPotions().get(0)
			.getDoses());
		assertEquals(storedTime(), store.get(PROFILE, FiresideConfig.POTION_STORAGE_QUEUED_AT_KEY));
		assertEquals("the bank's time is unchanged",
			String.valueOf(START.toEpochMilli()), store.get(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY));
	}

	@Test
	public void anUnreadableOrFutureTimeDoesNotBlockTheHop()
	{
		store.set(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY, "not a time");
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(1, banks().size());

		// The clock moved back: a stored time in the future must not block the bank for good.
		store.set(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY,
			String.valueOf(clock.instant().plus(Duration.ofHours(5)).toEpochMilli()));
		later(Duration.ofMinutes(1));
		deposit(SHARKS, 10);
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(2, banks().size());
	}

	@Test
	public void aSkippedBankShowsAStatusUntilTheNextGoodSnapshot()
	{
		view.bank = new ArrayList<>(Arrays.asList(slot(WHIP, 1), slot(ItemID.BANK_FILLER, 0)));
		tracker.onBankClosed();
		tracker.queueLatest();
		assertTrue(banks().isEmpty());
		assertEquals("potion storage is still sent", 1, potionEvents().size());
		assertEquals(Collections.singletonList(BankTracker.SKIPPED_STATUS), statuses);
		assertNull(store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));

		tracker.onBankClosed();
		assertEquals("shown once", 1, statuses.size());

		view.bank = new ArrayList<>(Arrays.asList(slot(WHIP, 1), slot(ItemID.BANK_FILLER, 1)));
		tracker.onBankClosed();
		tracker.queueLatest();
		assertEquals(1, banks().size());
		assertEquals(Arrays.asList(BankTracker.SKIPPED_STATUS, null), statuses);
	}

	@Test
	public void anOldServerClearsTheHashesAndTimesSoTheBankIsSentAgainAfterTheUpgrade()
	{
		// Version unknown (offline): queued as normal, hash and time stored.
		tracker.onServerContract(null);
		tracker.onBankClosed();
		tracker.queueLatest();
		assertEquals(1, banks().size());
		assertEquals(bankOf(banks().get(0)).getContentHash(), store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));
		store.set(OTHER_PROFILE, FiresideConfig.BANK_HASH_KEY, "sha256:other");
		// A held change too.
		deposit(SHARKS, 1);
		later(Duration.ofMinutes(1));
		tracker.onBankClosed();

		// verify: the server is older than 1.19.0, so it rejects these events.
		tracker.onServerContract(SemVer.parse("1.18.0"));
		assertNull(store.get(PROFILE, FiresideConfig.BANK_HASH_KEY));
		assertNull(store.get(PROFILE, FiresideConfig.POTION_STORAGE_HASH_KEY));
		assertNull(store.get(PROFILE, FiresideConfig.BANK_QUEUED_AT_KEY));
		assertNull(store.get(PROFILE, FiresideConfig.POTION_STORAGE_QUEUED_AT_KEY));
		assertNull("every account", store.get(OTHER_PROFILE, FiresideConfig.BANK_HASH_KEY));
		tracker.queueLatest();
		assertEquals("the held change is dropped", 1, banks().size());

		// Nothing is read while the server is old.
		later(Duration.ofMinutes(30));
		tracker.onBankClosed();
		tracker.queueLatest();
		assertEquals(1, banks().size());

		// Upgraded: the same bank is sent again, and a hop may send it (no time stored).
		tracker.onServerContract(SemVer.parse("1.19.0"));
		tracker.onBankClosed();
		tracker.onHop();
		assertEquals(2, banks().size());
		assertEquals(2, potionEvents().size());
	}
}
