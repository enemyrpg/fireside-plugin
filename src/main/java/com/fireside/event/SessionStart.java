package com.fireside.event;

import java.util.List;
import lombok.NonNull;
import lombok.Value;

/** {@code session.start}: at login and after a world hop. */
@Value
public class SessionStart implements EventPayload
{
	@NonNull
	String displayName;
	@NonNull
	AccountType accountType;
	int world;
	/** RuneLite {@code WorldType} names ({@code UPPER_SNAKE_CASE}); empty on a plain F2P world. */
	@NonNull
	List<String> worldTypes;
	@NonNull
	String pluginVersion;

	@Override
	public EventType type()
	{
		return EventType.SESSION_START;
	}
}
