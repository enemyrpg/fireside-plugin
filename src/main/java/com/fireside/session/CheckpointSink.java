package com.fireside.session;

/**
 * Where {@link SessionTracker} hands its crash checkpoints. The plugin
 * writes them on its executor ({@link CheckpointStore}); never blocks.
 */
public interface CheckpointSink
{
	CheckpointSink NONE = new CheckpointSink()
	{
		@Override
		public void save(SessionCheckpoint checkpoint)
		{
		}

		@Override
		public void clear(String sessionId)
		{
		}
	};

	/** The running session's latest checkpoint (at start, then every minute). */
	void save(SessionCheckpoint checkpoint);

	/** The session ended cleanly: its checkpoint is no longer needed. */
	void clear(String sessionId);
}
