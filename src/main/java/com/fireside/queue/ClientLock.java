package com.fireside.queue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Proof that a client's queue is still in use: an exclusive OS file lock on
 * {@code <token>.lock}, held for as long as the queue is open. The operating
 * system releases it when the process ends, also on a crash or a kill, so a
 * queue counts as abandoned exactly when its lock can be taken (or its lock
 * file is gone).
 * <ul>
 * <li>The lock file is created and locked <em>before</em> the client's folder
 * exists, so a folder never looks abandoned while its client runs.</li>
 * <li>The lock file sits next to the folder, not in it, so another client can
 * rename the folder once the owner is gone (Windows can't rename a folder that
 * has an open file in it).</li>
 * <li>Within one JVM, closing any channel to a file may release all of the
 * process's locks on it. So the tokens held in this JVM are kept in a static
 * set, checked first, and the lock file of a held token is never opened.
 * This is what keeps a plugin restart (old and new instance in one JVM) safe.</li>
 * </ul>
 * Tokens are random UUIDs and never reused.
 */
@Slf4j
final class ClientLock
{
	static final String LOCK_SUFFIX = ".lock";
	private static final Pattern TOKEN = Pattern.compile(
		"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

	/** Tokens whose lock is held by this JVM (any plugin instance). */
	private static final Set<String> HELD = ConcurrentHashMap.newKeySet();

	private final String token;
	private final Filepath file;
	private final FileChannel channel;
	private final FileLock lock;

	private ClientLock(String token, Filepath file, FileChannel channel, FileLock lock)
	{
		this.token = token;
		this.file = file;
		this.channel = channel;
		this.lock = lock;
	}

	/** Creates a new token's lock file in {@code clientsDir} and locks it. */
	static ClientLock acquire(Filepath clientsDir) throws IOException
	{
		String token = UUID.randomUUID().toString();
		// Before the file exists, so this JVM never opens it while it is being locked.
		HELD.add(token);
		Filepath file = lockFile(clientsDir, token);
		FileChannel channel = null;
		try
		{
			channel = file.openFileChannel(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
				StandardOpenOption.WRITE);
			FileLock lock = channel.tryLock();
			if (lock == null)
			{
				throw new IOException("Could not lock a new queue lock file");
			}
			return new ClientLock(token, file, channel, lock);
		}
		catch (IOException | RuntimeException e)
		{
			if (channel != null)
			{
				try
				{
					channel.close();
				}
				catch (IOException suppressed)
				{
					e.addSuppressed(suppressed);
				}
			}
			HELD.remove(token);
			throw e;
		}
	}

	String token()
	{
		return token;
	}

	/** Releases the lock and deletes the lock file (best effort: another client cleans up later). */
	void release()
	{
		try
		{
			lock.release();
		}
		catch (IOException e)
		{
			log.debug("Could not release the queue lock", e);
		}
		try
		{
			channel.close();
		}
		catch (IOException e)
		{
			log.debug("Could not close the queue lock file", e);
		}
		HELD.remove(token);
		try
		{
			file.deleteIfExists();
		}
		catch (IOException e)
		{
			// Released, so it reads as abandoned; another client deletes it.
			log.debug("Could not delete the queue lock file", e);
		}
	}

	/**
	 * Whether the client with this token is gone: its lock file is missing or
	 * can be locked. Never true for a token held in this JVM.
	 */
	static boolean isGone(Filepath clientsDir, String token)
	{
		if (HELD.contains(token))
		{
			return false;
		}
		try (FileChannel channel = lockFile(clientsDir, token).openFileChannel(StandardOpenOption.READ,
			StandardOpenOption.WRITE))
		{
			FileLock lock;
			try
			{
				lock = channel.tryLock();
			}
			catch (OverlappingFileLockException e)
			{
				// Another thread of this JVM is checking it right now.
				return false;
			}
			if (lock == null)
			{
				// Another process holds it.
				return false;
			}
			lock.release();
			return true;
		}
		catch (NoSuchFileException e)
		{
			return true;
		}
		catch (IOException e)
		{
			log.debug("Could not check a queue lock", e);
			return false;
		}
	}

	static Filepath lockFile(Filepath clientsDir, String token)
	{
		return clientsDir.joinSegment(token + LOCK_SUFFIX);
	}

	static boolean isToken(String s)
	{
		return TOKEN.matcher(s).matches();
	}
}
