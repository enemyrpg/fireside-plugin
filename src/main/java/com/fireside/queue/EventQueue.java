package com.fireside.queue;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.fireside.event.Timestamps;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The on-disk event queue of one running client: one event per line (JSONL)
 * in {@code clients/<token>/}{@value #PENDING_FILE} in the plugin's queue
 * folder, and a local error log of events the server rejected in
 * {@value #REJECTED_FILE} at the top of the queue folder (shared by all
 * clients, append only).
 * <p>
 * <b>One queue per client.</b> Several clients (one per account) can run at
 * once. Each gets its own folder, named by a new random token every time the
 * queue opens, and holds an OS file lock on {@code clients/<token>.lock} for
 * as long as it is open ({@link ClientLock}). So a client only ever sends,
 * counts and rewrites its own events. A queue whose client is gone (closed
 * with events left, crashed or killed) is claimed by the next client that
 * opens its queue or starts a sync ({@link #adoptLeftovers}), and its events
 * are moved into that client's queue, once ({@link Leftovers}).
 * <ul>
 * <li>New events are appended and flushed to disk ({@code force}) right away.</li>
 * <li>Events are removed only by rewriting the file to a temp file and moving it
 * over the old one atomically, so a crash leaves either the old or the new file.</li>
 * <li>Rejected events are written to the error log <em>before</em> they are
 * removed from the queue, so a crash in between can only log them twice.</li>
 * <li>A line that can't be read (e.g. a write cut off by a crash) is moved to the
 * error log when the queue is opened, never silently dropped.</li>
 * </ul>
 * Events are not all kept in memory: the queue keeps a count and reads from the
 * file when a batch is sent. Not thread-safe; use it from the plugin's executor only.
 */
@Slf4j
public class EventQueue
{
	public static final String PENDING_FILE = "pending.jsonl";
	public static final String REJECTED_FILE = "rejected.jsonl";
	/** The folder with one queue folder (and lock file) per client. */
	public static final String CLIENTS_DIR = "clients";
	static final String TEMP_FILE = "pending.jsonl.tmp";

	private static final String ID_PREFIX = "{\"eventId\":\"";
	private static final int UUID_LENGTH = 36;

	private final Filepath root;
	private final Filepath clients;
	private final Filepath rejected;
	private final Gson gson;
	private final Clock clock;

	/** Held from the first {@link #open()} until {@link #close()}. */
	@Nullable
	private ClientLock lock;
	/** This client's folder and files; set with the lock. */
	private Filepath dir;
	private Filepath pending;
	private Filepath temp;

	private boolean open;
	private int size;
	private long rejectedCount;

	/**
	 * @param root the queue folder (created by {@link #open()} if missing)
	 */
	public EventQueue(Filepath root, Gson gson, Clock clock)
	{
		this.root = root;
		this.clients = root.joinSegment(CLIENTS_DIR);
		this.rejected = root.joinSegment(REJECTED_FILE);
		this.gson = gson;
		this.clock = clock;
	}

	/**
	 * Takes a new token and its lock, creates this client's folder, counts the
	 * rejected events, and adopts the queues of clients that are gone.
	 */
	public void open() throws IOException
	{
		clients.createDirectories();
		if (lock == null)
		{
			lock = ClientLock.acquire(clients);
			dir = clients.joinSegment(lock.token());
			pending = dir.joinSegment(PENDING_FILE);
			temp = dir.joinSegment(TEMP_FILE);
		}
		dir.createDirectories();
		temp.deleteIfExists();

		rejectedCount = 0;
		if (rejected.exists())
		{
			endWithNewline(rejected);
			try (BufferedReader reader = rejected.openBufferedReader())
			{
				for (String line; (line = reader.readLine()) != null; )
				{
					if (!line.trim().isEmpty())
					{
						rejectedCount++;
					}
				}
			}
		}

		size = 0;
		if (pending.exists())
		{
			List<String> unreadable = new ArrayList<>();
			boolean tornEnd = !endsWithNewline(pending);
			try (BufferedReader reader = pending.openBufferedReader())
			{
				for (String line; (line = reader.readLine()) != null; )
				{
					if (line.trim().isEmpty())
					{
						continue;
					}
					if (eventIdOf(line) == null)
					{
						unreadable.add(line);
					}
					else
					{
						size++;
					}
				}
			}
			if (!unreadable.isEmpty())
			{
				log.warn("Moving {} unreadable line(s) from the event queue to the error log", unreadable.size());
				appendLines(rejected, toUnreadableLogLines(unreadable));
				rejectedCount += unreadable.size();
			}
			if (!unreadable.isEmpty() || tornEnd)
			{
				rewrite(Collections.emptySet());
			}
		}
		open = true;
		try
		{
			adoptLeftovers();
		}
		catch (IOException e)
		{
			// This queue works without it; tried again at every sync.
			log.debug("Could not adopt the queues of other clients", e);
		}
		log.debug("Event queue opened: {} queued, {} rejected", size, rejectedCount);
	}

	/**
	 * Moves the events of every queue whose client is gone into this queue
	 * (each event once, skipping IDs already here), then deletes that queue.
	 * Unreadable lines go to the error log. Cheap when there is nothing to
	 * adopt: one listing of the clients folder.
	 *
	 * @return the number of events added to this queue
	 */
	public int adoptLeftovers() throws IOException
	{
		checkOpen();
		List<Filepath> claimed = new Leftovers(root, clients, lock.token(), clock).claim();
		if (claimed.isEmpty())
		{
			return 0;
		}
		Set<String> known = idsInQueue();
		int adopted = 0;
		for (Filepath folder : claimed)
		{
			adopted += merge(folder, known);
			// Only after the events are on disk here: a crash before this merges the folder again, by ID.
			folder.deleteRecursively();
			String original = Leftovers.originalOf(folder.getFileName());
			if (ClientLock.isToken(original))
			{
				try
				{
					ClientLock.lockFile(clients, original).deleteIfExists();
				}
				catch (IOException e)
				{
					log.debug("Could not delete the lock file of an adopted queue", e);
				}
			}
		}
		if (adopted > 0)
		{
			log.debug("Adopted {} event(s) queued by a client that is gone", adopted);
		}
		return adopted;
	}

	/**
	 * Releases this client's lock. An empty queue's folder is deleted first; a
	 * queue with events is left for the next client to adopt. Events can't be
	 * added afterwards; {@link #open()} starts again with a new token.
	 */
	public void close()
	{
		if (lock == null)
		{
			return;
		}
		if (open && size == 0)
		{
			try
			{
				dir.deleteRecursively();
			}
			catch (IOException e)
			{
				log.debug("Could not delete the empty queue folder", e);
			}
		}
		open = false;
		lock.release();
		lock = null;
	}

	/** This client's queue file, or {@code null} before {@link #open()}. */
	@Nullable
	public Filepath pendingFile()
	{
		return pending;
	}

	/** Appends the readable, new events of a claimed folder; logs unreadable lines. */
	private int merge(Filepath folder, Set<String> known) throws IOException
	{
		Filepath file = folder.joinSegment(PENDING_FILE);
		if (!file.exists())
		{
			return 0;
		}
		List<String> fresh = new ArrayList<>();
		List<String> unreadable = new ArrayList<>();
		try (BufferedReader reader = file.openBufferedReader())
		{
			for (String line; (line = reader.readLine()) != null; )
			{
				if (line.trim().isEmpty())
				{
					continue;
				}
				String id = eventIdOf(line);
				if (id == null)
				{
					unreadable.add(line);
				}
				else if (known.add(id.toLowerCase(Locale.ROOT)))
				{
					fresh.add(line);
				}
			}
		}
		if (!unreadable.isEmpty())
		{
			log.warn("Moving {} unreadable line(s) from an adopted event queue to the error log", unreadable.size());
			appendLines(rejected, toUnreadableLogLines(unreadable));
			rejectedCount += unreadable.size();
		}
		if (!fresh.isEmpty())
		{
			appendLines(pending, fresh);
			size += fresh.size();
		}
		return fresh.size();
	}

	/** The (lowercase) IDs in this client's queue file. */
	private Set<String> idsInQueue() throws IOException
	{
		Set<String> ids = new HashSet<>();
		if (pending.exists())
		{
			try (BufferedReader reader = pending.openBufferedReader())
			{
				for (String line; (line = reader.readLine()) != null; )
				{
					String id = eventIdOf(line);
					if (id != null)
					{
						ids.add(id.toLowerCase(Locale.ROOT));
					}
				}
			}
		}
		return ids;
	}

	/** Appends events (JSON lines without line breaks) and flushes them to disk. */
	public void append(List<String> jsonLines) throws IOException
	{
		checkOpen();
		if (jsonLines.isEmpty())
		{
			return;
		}
		for (String line : jsonLines)
		{
			if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0 || eventIdOf(line) == null)
			{
				throw new IllegalArgumentException("not a single-line event");
			}
		}
		appendLines(pending, jsonLines);
		size += jsonLines.size();
	}

	/**
	 * The oldest events, at most {@code maxEvents} and at most {@code maxBodyBytes}
	 * for the whole request body ({@code {"events":[...]}}). Always at least one
	 * event if the queue is not empty, even if that one is too big on its own.
	 */
	public List<QueuedEvent> head(int maxEvents, long maxBodyBytes) throws IOException
	{
		checkOpen();
		List<QueuedEvent> batch = new ArrayList<>();
		if (size == 0 || !pending.exists())
		{
			return batch;
		}
		long bytes = bodyOverhead();
		try (BufferedReader reader = pending.openBufferedReader())
		{
			for (String line; batch.size() < maxEvents && (line = reader.readLine()) != null; )
			{
				String id = eventIdOf(line);
				if (id == null)
				{
					continue;
				}
				QueuedEvent event = new QueuedEvent(id, line);
				long added = event.byteSize() + (batch.isEmpty() ? 0 : 1);
				if (!batch.isEmpty() && bytes + added > maxBodyBytes)
				{
					break;
				}
				bytes += added;
				batch.add(event);
			}
		}
		return batch;
	}

	/** Bytes in {@code {"events":[]}}, without the events and the commas between them. */
	public static int bodyOverhead()
	{
		return "{\"events\":[]}".length();
	}

	/**
	 * Logs {@code rejectedEvents} to the error log, then removes them and every
	 * event in {@code confirmedIds} from the queue. IDs are matched ignoring case.
	 */
	public void remove(Collection<String> confirmedIds, List<RejectedEvent> rejectedEvents) throws IOException
	{
		checkOpen();
		Set<String> ids = new HashSet<>();
		for (String id : confirmedIds)
		{
			ids.add(id.toLowerCase(Locale.ROOT));
		}
		if (!rejectedEvents.isEmpty())
		{
			List<String> lines = new ArrayList<>();
			for (RejectedEvent r : rejectedEvents)
			{
				lines.add(toRejectedLogLine(r));
				ids.add(r.getEvent().getEventId().toLowerCase(Locale.ROOT));
			}
			appendLines(rejected, lines);
			rejectedCount += lines.size();
		}
		if (!ids.isEmpty())
		{
			rewrite(ids);
		}
	}

	public int size()
	{
		return size;
	}

	/** Lines in the error log. */
	public long rejectedCount()
	{
		return rejectedCount;
	}

	/** Copies the queue without the given (lowercase) IDs to the temp file, then moves it into place. */
	private void rewrite(Set<String> removeIds) throws IOException
	{
		int kept = 0;
		try (FileChannel channel = temp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING);
			Writer writer = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(channel),
				StandardCharsets.UTF_8)))
		{
			if (pending.exists())
			{
				try (BufferedReader reader = pending.openBufferedReader())
				{
					for (String line; (line = reader.readLine()) != null; )
					{
						String id = eventIdOf(line);
						if (id == null || removeIds.contains(id.toLowerCase(Locale.ROOT)))
						{
							continue;
						}
						writer.write(line);
						writer.write('\n');
						kept++;
					}
				}
			}
			writer.flush();
			channel.force(true);
		}
		try
		{
			temp.moveTo(pending, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		}
		catch (AtomicMoveNotSupportedException e)
		{
			temp.moveTo(pending, StandardCopyOption.REPLACE_EXISTING);
		}
		size = kept;
	}

	/** Appends whole lines and flushes. If the write fails, cuts the file back so no half line is left. */
	private static void appendLines(Filepath file, List<String> lines) throws IOException
	{
		StringBuilder sb = new StringBuilder();
		for (String line : lines)
		{
			sb.append(line).append('\n');
		}
		ByteBuffer bytes = ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.UTF_8));
		try (FileChannel channel = file.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.APPEND))
		{
			long before = channel.size();
			try
			{
				while (bytes.hasRemaining())
				{
					channel.write(bytes);
				}
				channel.force(false);
			}
			catch (IOException e)
			{
				try
				{
					channel.truncate(before);
				}
				catch (IOException suppressed)
				{
					e.addSuppressed(suppressed);
				}
				throw e;
			}
		}
	}

	private static boolean endsWithNewline(Filepath file) throws IOException
	{
		try (FileChannel channel = file.openFileChannel(StandardOpenOption.READ))
		{
			long length = channel.size();
			if (length == 0)
			{
				return true;
			}
			ByteBuffer last = ByteBuffer.allocate(1);
			channel.read(last, length - 1);
			return last.get(0) == '\n';
		}
	}

	/** So a line cut off by a crash is not glued to the next one. */
	private static void endWithNewline(Filepath file) throws IOException
	{
		if (!endsWithNewline(file))
		{
			appendLines(file, Collections.singletonList(""));
		}
	}

	/**
	 * The event's ID, or {@code null} if the line is not a readable event.
	 * Lines written by the plugin start with the ID, so most need no parsing.
	 */
	@Nullable
	static String eventIdOf(String line)
	{
		int end = ID_PREFIX.length() + UUID_LENGTH;
		if (line.startsWith(ID_PREFIX) && line.length() > end && line.charAt(end) == '"'
			&& line.endsWith("}") && isUuid(line.substring(ID_PREFIX.length(), end)))
		{
			return line.substring(ID_PREFIX.length(), end);
		}
		try
		{
			JsonElement element = new JsonParser().parse(line);
			if (element.isJsonObject())
			{
				JsonElement id = element.getAsJsonObject().get("eventId");
				if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()
					&& isUuid(id.getAsString()))
				{
					return id.getAsString();
				}
			}
		}
		catch (JsonParseException | IllegalStateException e)
		{
			// Unreadable line.
		}
		return null;
	}

	private static boolean isUuid(String s)
	{
		if (s.length() != UUID_LENGTH)
		{
			return false;
		}
		for (int i = 0; i < s.length(); i++)
		{
			char c = s.charAt(i);
			boolean dash = i == 8 || i == 13 || i == 18 || i == 23;
			if (dash ? c != '-' : Character.digit(c, 16) < 0)
			{
				return false;
			}
		}
		return true;
	}

	private String toRejectedLogLine(RejectedEvent r)
	{
		JsonObject entry = new JsonObject();
		entry.addProperty("loggedAt", Timestamps.format(clock.instant()));
		if (r.getHttpStatus() != null)
		{
			entry.addProperty("httpStatus", r.getHttpStatus());
		}
		entry.addProperty("error", r.getError());
		entry.add("event", new JsonParser().parse(r.getEvent().getJson()));
		return gson.toJson(entry);
	}

	private List<String> toUnreadableLogLines(List<String> lines)
	{
		String now = Timestamps.format(clock.instant());
		List<String> out = new ArrayList<>();
		for (String line : lines)
		{
			JsonObject entry = new JsonObject();
			entry.addProperty("loggedAt", now);
			entry.addProperty("error", "Unreadable line in the queue file (e.g. cut off by a crash)");
			entry.addProperty("line", line);
			out.add(gson.toJson(entry));
		}
		return out;
	}

	private void checkOpen()
	{
		if (!open)
		{
			throw new IllegalStateException("queue not open");
		}
	}
}
