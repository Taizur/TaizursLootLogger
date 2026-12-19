package com.taizur.lootlogger;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(TaizursLootLoggerConfig.GROUP)
public interface TaizursLootLoggerConfig extends Config
{
	String GROUP = "taizurslootlogger";
	String CLAIM_LEGACY_KEY = "claimLegacyLoot";

	@ConfigItem(
		keyName = CLAIM_LEGACY_KEY,
		name = "Add legacy loot to this account",
		description = "Adds loot that was logged before account tracking to the account you're logged into. "
			+ "Turns itself back off when it's done.",
		position = 0
	)
	default boolean claimLegacyLoot()
	{
		return false;
	}
}
