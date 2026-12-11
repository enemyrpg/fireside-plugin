package com.fireside.event;

import com.google.gson.annotations.SerializedName;
import lombok.NonNull;
import lombok.Value;

/**
 * {@code session.end}: at logout, hop, when the client closes or the plugin
 * stops, and after a crash (sent at the next start from the checkpoint).
 */
@Value
public class SessionEnd implements EventPayload
{
	public enum Reason
	{
		@SerializedName("logout")
		LOGOUT,
		@SerializedName("client_closed")
		CLIENT_CLOSED,
		@SerializedName("hop")
		HOP,
		/** The plugin stopped (or "Send data" was turned off) while the game went on. */
		@SerializedName("plugin_stopped")
		PLUGIN_STOPPED,
		/** The client never ended the session; sent later from the crash checkpoint. */
		@SerializedName("crashed")
		CRASHED,
	}

	@NonNull
	Reason reason;

	@Override
	public EventType type()
	{
		return EventType.SESSION_END;
	}
}
