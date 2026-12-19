package com.taizur.lootlogger;

import com.google.inject.Provides;
import java.io.IOException;
import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.ItemComposition;
import net.runelite.api.Player;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;

@PluginDescriptor(
	name = "CSV Lifetime Drop Ledger"
)
@Slf4j
public class TaizursLootLoggerPlugin extends Plugin
{
	// What client.getAccountHash() returns when nobody is logged in.
	private static final long NO_ACCOUNT = -1L;

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private ItemManager itemManager;

	@Inject
	private ConfigManager configManager;

	@Inject
	private DropLedger ledger;

	@Inject
	private CsvDropRepository repository;

	private ExecutorService fileExecutor;

	// Which account's loot is in the ledger right now.
	private long currentAccountHash = NO_ACCOUNT;

	// True once that account's file has been read into the ledger. We never save before this,
	// or we'd overwrite the file with only this session's drops.
	private boolean accountLoaded = false;

	// Login stuff that has to wait until the player actually exists (name, chat message).
	private boolean pendingLoginTasks = false;

	private boolean legacyLootWaiting = false;

	@Provides
	TaizursLootLoggerConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(TaizursLootLoggerConfig.class);
	}

	@Override
	protected void startUp()
	{
		fileExecutor = Executors.newSingleThreadExecutor();

		submitFileTask(() ->
		{
			try
			{
				repository.initialize();
			}
			catch (IOException e)
			{
				log.error("Failed to set up the loot log folder", e);
			}
		});

		// If the plugin gets turned on while you're already logged in, there's no login event,
		// so load the current account right away.
		clientThread.invoke(() ->
		{
			if (client.getGameState() == GameState.LOGGED_IN)
			{
				switchToAccount(client.getAccountHash());
			}
		});
	}

	@Override
	protected void shutDown()
	{
		// shutdown() instead of shutdownNow(): a save that's already running gets to finish,
		// so a file can't get cut off halfway through.
		fileExecutor.shutdown();
		resetAccountState();
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();

		if (state == GameState.LOGGED_IN)
		{
			// This also fires after loading screens and world hops. switchToAccount ignores
			// those because the account hash hasn't changed.
			switchToAccount(client.getAccountHash());
		}
		else if (state == GameState.LOGIN_SCREEN)
		{
			// Everything is saved after each drop, so there's nothing to save here.
			resetAccountState();
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!pendingLoginTasks || !accountLoaded)
		{
			return;
		}

		Player player = client.getLocalPlayer();

		if (player == null || player.getName() == null)
		{
			return;
		}

		pendingLoginTasks = false;

		long accountHash = currentAccountHash;
		// RuneLite uses non-breaking spaces in names. Swap them for normal ones.
		String name = player.getName().replace('\u00A0', ' ');

		submitFileTask(() ->
		{
			try
			{
				repository.saveAccountName(accountHash, name);
			}
			catch (IOException e)
			{
				log.error("Failed to save account name", e);
			}
		});

		if (legacyLootWaiting)
		{
			sendChat("You have loot from before account tracking. Turn on 'Add legacy loot to this account' "
				+ "in the plugin settings to add it to this account.");
		}
	}

	@Subscribe
	public void onServerNpcLoot(ServerNpcLoot lootEvent)
	{
		if (currentAccountHash == NO_ACCOUNT)
		{
			return;
		}

		for (ItemStack loot : lootEvent.getItems())
		{
			int id = loot.getId();
			long quantity = loot.getQuantity();
			ItemComposition composition = itemManager.getItemComposition(id);
			String name = composition.getName();
			ledger.addDrop(id, name, quantity);
		}

		// If the account file is still loading, these drops stay in the ledger. They get
		// merged with the file and saved as soon as loading finishes.
		if (accountLoaded)
		{
			saveCurrentAccount();
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!TaizursLootLoggerConfig.GROUP.equals(event.getGroup())
			|| !TaizursLootLoggerConfig.CLAIM_LEGACY_KEY.equals(event.getKey())
			|| !"true".equals(event.getNewValue()))
		{
			return;
		}

		// It's a one-time action, not a mode, so flip it right back off.
		configManager.setConfiguration(TaizursLootLoggerConfig.GROUP, TaizursLootLoggerConfig.CLAIM_LEGACY_KEY, false);
		clientThread.invoke(this::claimLegacyLoot);
	}

	private void switchToAccount(long accountHash)
	{
		if (accountHash == NO_ACCOUNT || accountHash == currentAccountHash)
		{
			return;
		}

		resetAccountState();
		currentAccountHash = accountHash;
		pendingLoginTasks = true;

		ExecutorService executor = fileExecutor;

		submitFileTask(() ->
		{
			try
			{
				Collection<DropTotal> loadedDrops = repository.load(accountHash);
				boolean legacyWaiting = repository.hasLegacyLoot();

				clientThread.invoke(() ->
				{
					// Skip it if you switched accounts or turned the plugin off while this was loading.
					if (currentAccountHash != accountHash || executor != fileExecutor || executor.isShutdown())
					{
						return;
					}

					// loadDrops adds onto anything already in the ledger, so drops that came in
					// during loading aren't lost.
					ledger.loadDrops(loadedDrops);
					ledger.updatePrices();
					accountLoaded = true;
					legacyLootWaiting = legacyWaiting;
					saveCurrentAccount();
				});
			}
			catch (IOException e)
			{
				// accountLoaded stays false, so nothing gets saved over the file this session.
				log.error("Failed to load loot for account {}", accountHash, e);
			}
		});
	}

	private void claimLegacyLoot()
	{
		if (currentAccountHash == NO_ACCOUNT || !accountLoaded)
		{
			sendChat("Log in to the account you want the legacy loot added to, then try again.");
			return;
		}

		long accountHash = currentAccountHash;
		ExecutorService executor = fileExecutor;

		submitFileTask(() ->
		{
			try
			{
				if (!repository.hasLegacyLoot())
				{
					clientThread.invoke(() -> sendChat("There's no legacy loot to add."));
					return;
				}

				Collection<DropTotal> legacyDrops = repository.loadLegacy();

				clientThread.invoke(() ->
				{
					if (currentAccountHash != accountHash || !accountLoaded
						|| executor != fileExecutor || executor.isShutdown())
					{
						sendChat("Your account changed before the legacy loot was added. Nothing was changed.");
						return;
					}

					ledger.loadDrops(legacyDrops);
					ledger.updatePrices();
					legacyLootWaiting = false;
					Collection<DropTotal> snapshot = ledger.snapshotDrops();

					executor.submit(() ->
					{
						try
						{
							repository.save(accountHash, snapshot);
						}
						catch (IOException e)
						{
							log.error("Failed to save after adding legacy loot", e);
							// The merge is only in memory. Reload this account from disk so the
							// legacy loot can't end up counted twice later.
							clientThread.invoke(() ->
							{
								if (currentAccountHash == accountHash)
								{
									resetAccountState();
									switchToAccount(accountHash);
								}
								sendChat("Couldn't add the legacy loot. Nothing was changed. Check the RuneLite log.");
							});
							return;
						}

						try
						{
							// Only retire the legacy file once the merged totals are safely saved.
							repository.markLegacyClaimed(accountHash);
							clientThread.invoke(() -> sendChat("Legacy loot added to this account."));
						}
						catch (IOException e)
						{
							log.error("Legacy loot was added, but the legacy file couldn't be renamed. "
								+ "Remove loot-log-legacy.csv by hand so it isn't added twice.", e);
							clientThread.invoke(() -> sendChat("Legacy loot was added, but the old file couldn't "
								+ "be renamed. Check the RuneLite log before claiming again."));
						}
					});
				});
			}
			catch (IOException e)
			{
				log.error("Failed to read legacy loot", e);
				clientThread.invoke(() -> sendChat("Couldn't read the legacy loot file. Check the RuneLite log."));
			}
		});
	}

	private void saveCurrentAccount()
	{
		long accountHash = currentAccountHash;
		Collection<DropTotal> snapshot = ledger.snapshotDrops();

		submitFileTask(() ->
		{
			try
			{
				repository.save(accountHash, snapshot);
			}
			catch (IOException e)
			{
				log.error("Failed to save loot data", e);
			}
		});
	}

	private void submitFileTask(Runnable task)
	{
		if (fileExecutor != null && !fileExecutor.isShutdown())
		{
			fileExecutor.submit(task);
		}
	}

	private void resetAccountState()
	{
		ledger.clear();
		currentAccountHash = NO_ACCOUNT;
		accountLoaded = false;
		pendingLoginTasks = false;
		legacyLootWaiting = false;
	}

	private void sendChat(String message)
	{
		client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", "Loot Ledger: " + message, null);
	}
}
