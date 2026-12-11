package com.fireside.queue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Finds queues whose client is gone and claims them for this client, so their
 * events are sent once, by exactly one client. A queue is claimed by an atomic
 * rename of its folder to {@code <original>.claimed-<this client>}: only one
 * rename can succeed, the same way session checkpoints are claimed. The caller
 * merges each claimed folder into its own queue and then deletes it.
 * <p>
 * Claimed are:
 * <ul>
 * <li>{@code clients/<token>/} whose client is gone ({@link ClientLock#isGone}).</li>
 * <li>{@code clients/<x>.claimed-<token>/} whose claimer is gone (it crashed
 * while merging), and this client's own claimed folders that are not deleted
 * yet. Merging is idempotent (by event ID), so merging one again is safe.</li>
 * <li>The shared {@code pending.jsonl} from before per-client queues, moved
 * into a new claimed folder.</li>
 * </ul>
 */
@Slf4j
final class Leftovers
{
	static final String CLAIM_INFIX = ".claimed-";
	static final String LEGACY_PREFIX = "legacy-";
	/** Lock files without a folder, and the legacy temp file, are deleted after this long. */
	static final Duration ORPHAN_AFTER = Duration.ofDays(1);
	private static final int LIST_ATTEMPTS = 5;

	private final Filepath root;
	private final Filepath clientsDir;
	private final String own;
	private final Clock clock;

	Leftovers(Filepath root, Filepath clientsDir, String own, Clock clock)
	{
		this.root = root;
		this.clientsDir = clientsDir;
		this.own = own;
		this.clock = clock;
	}

	/** Claims every abandoned queue and returns the claimed folders. */
	List<Filepath> claim() throws IOException
	{
		List<Filepath> claimed = new ArrayList<>();
		claimLegacy(claimed);
		List<Filepath> entries = list();
		Set<String> folders = new HashSet<>();
		for (Filepath entry : entries)
		{
			if (entry.isDirectory())
			{
				folders.add(entry.getFileName());
			}
		}
		for (Filepath entry : entries)
		{
			String name = entry.getFileName();
			if (folders.contains(name))
			{
				claimFolder(entry, name, claimed);
			}
			else if (name.endsWith(ClientLock.LOCK_SUFFIX))
			{
				String token = name.substring(0, name.length() - ClientLock.LOCK_SUFFIX.length());
				if (ClientLock.isToken(token) && !token.equals(own) && !folders.contains(token))
				{
					deleteOrphanLock(entry, token);
				}
			}
		}
		return claimed;
	}

	/**
	 * The entries of the clients folder. Another client may rename or delete an
	 * entry while it is listed, which fails the listing; it is then listed again.
	 */
	private List<Filepath> list() throws IOException
	{
		for (int attempt = 1; ; attempt++)
		{
			try (Stream<Filepath> listing = clientsDir.walk(1))
			{
				return listing.filter(p -> !p.equals(clientsDir)).collect(Collectors.toList());
			}
			catch (UncheckedIOException e)
			{
				if (attempt >= LIST_ATTEMPTS)
				{
					throw e.getCause();
				}
			}
		}
	}

	/** The token (or legacy name) a claimed folder came from. */
	static String originalOf(String claimedName)
	{
		int at = claimedName.lastIndexOf(CLAIM_INFIX);
		return at < 0 ? claimedName : claimedName.substring(0, at);
	}

	private void claimFolder(Filepath folder, String name, List<Filepath> claimed)
	{
		int at = name.lastIndexOf(CLAIM_INFIX);
		if (at >= 0)
		{
			String claimer = name.substring(at + CLAIM_INFIX.length());
			if (claimer.equals(own))
			{
				// Claimed by this client earlier and not deleted yet.
				claimed.add(folder);
			}
			else if (ClientLock.isToken(claimer) && ClientLock.isGone(clientsDir, claimer))
			{
				rename(folder, name.substring(0, at), claimed);
			}
		}
		else if (ClientLock.isToken(name) && !name.equals(own) && ClientLock.isGone(clientsDir, name))
		{
			rename(folder, name, claimed);
		}
	}

	private void rename(Filepath folder, String original, List<Filepath> claimed)
	{
		Filepath target = clientsDir.joinSegment(original + CLAIM_INFIX + own);
		try
		{
			folder.moveTo(target, StandardCopyOption.ATOMIC_MOVE);
			claimed.add(target);
		}
		catch (NoSuchFileException e)
		{
			// Claimed by another client.
		}
		catch (IOException e)
		{
			// E.g. a file in it still open on Windows: tried again at the next sync.
			log.debug("Could not claim a queue left by another client", e);
		}
	}

	/** Moves the shared queue file from before per-client queues into a claimed folder. */
	private void claimLegacy(List<Filepath> claimed) throws IOException
	{
		Filepath legacy = root.joinSegment(EventQueue.PENDING_FILE);
		if (legacy.exists())
		{
			Filepath target = clientsDir.joinSegment(LEGACY_PREFIX + UUID.randomUUID() + CLAIM_INFIX + own);
			target.createDirectories();
			try
			{
				legacy.moveTo(target.joinSegment(EventQueue.PENDING_FILE), StandardCopyOption.ATOMIC_MOVE);
				claimed.add(target);
			}
			catch (IOException e)
			{
				if (!(e instanceof NoSuchFileException))
				{
					log.debug("Could not claim the old shared event queue", e);
				}
				target.deleteRecursively();
			}
		}
		Filepath legacyTemp = root.joinSegment(EventQueue.TEMP_FILE);
		if (legacyTemp.exists() && isOld(legacyTemp))
		{
			// Left by a plugin version from before per-client queues, which is not running any more.
			legacyTemp.deleteIfExists();
		}
	}

	/**
	 * A lock file whose folder is gone (a client that stopped between deleting
	 * its folder and its lock file). Only old ones: a starting client creates
	 * its lock file a moment before it locks it and creates its folder.
	 */
	private void deleteOrphanLock(Filepath file, String token)
	{
		try
		{
			if (isOld(file) && ClientLock.isGone(clientsDir, token))
			{
				file.deleteIfExists();
			}
		}
		catch (IOException e)
		{
			log.debug("Could not delete an unused queue lock file", e);
		}
	}

	private boolean isOld(Filepath file) throws IOException
	{
		return Duration.between(file.getLastModifiedTime().toInstant(), clock.instant()).compareTo(ORPHAN_AFTER) > 0;
	}
}
