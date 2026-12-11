package com.fireside.session;

import com.fireside.event.AccountType;
import com.fireside.event.XpSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import javax.annotation.Nullable;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.WorldType;
import net.runelite.api.gameval.VarbitID;

/** {@link GameView} over the RuneLite client. Client thread only. */
@Slf4j
public class ClientGameView implements GameView
{
	private final Client client;

	@Inject
	public ClientGameView(Client client)
	{
		this.client = client;
	}

	@Override
	public long accountHash()
	{
		return client.getAccountHash();
	}

	@Nullable
	@Override
	public String displayName()
	{
		Player player = client.getLocalPlayer();
		return player == null ? null : player.getName();
	}

	@Override
	public AccountType accountType()
	{
		return accountType(client.getVarbitValue(VarbitID.IRONMAN));
	}

	/** The {@code IRONMAN} varbit (0–6) in contract order. */
	static AccountType accountType(int varbit)
	{
		AccountType[] types = AccountType.values();
		if (varbit < 0 || varbit >= types.length)
		{
			log.debug("Unknown account type varbit value {}; sending NORMAL", varbit);
			return AccountType.NORMAL;
		}
		return types[varbit];
	}

	@Override
	public int world()
	{
		return client.getWorld();
	}

	@Override
	public int idleTicks()
	{
		return Math.min(client.getMouseIdleTicks(), client.getKeyboardIdleTicks());
	}

	@Override
	public List<String> worldTypes()
	{
		List<String> worldTypes = new ArrayList<>();
		for (WorldType type : client.getWorldType())
		{
			worldTypes.add(type.name());
		}
		return worldTypes;
	}

	@Nullable
	@Override
	public Map<String, XpSnapshot.SkillXp> skills()
	{
		return skills(client::getSkillExperience, client::getRealSkillLevel);
	}

	/**
	 * Every {@link Skill} ({@code values()} leaves out the deprecated overall
	 * entry). Null while any real level is 0: every skill starts at level 1,
	 * so 0 means the stats are not loaded yet.
	 */
	@Nullable
	static Map<String, XpSnapshot.SkillXp> skills(ToIntFunction<Skill> xp, ToIntFunction<Skill> realLevel)
	{
		Map<String, XpSnapshot.SkillXp> skills = new LinkedHashMap<>();
		for (Skill skill : Skill.values())
		{
			int level = realLevel.applyAsInt(skill);
			if (level < 1)
			{
				return null;
			}
			skills.put(skill.name(), new XpSnapshot.SkillXp(xp.applyAsInt(skill), level));
		}
		return skills;
	}
}
