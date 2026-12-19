package com.taizur.lootlogger;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;

@Slf4j
public class CsvDropRepository
{
	private static final String HEADER = "Item ID,Item Name,Tradeable,Total Quantity,GE Price";

	// The single file older versions of the plugin wrote everything to.
	private static final String OLD_FILE_NAME = "loot-log.csv";
	// Where that old file gets moved until someone claims it for an account.
	private static final String LEGACY_FILE_NAME = "loot-log-legacy.csv";
	// Account hash -> latest RSN, so a person (or the server) can tell whose file is whose.
	private static final String ACCOUNTS_FILE_NAME = "accounts.properties";

	private final File pluginDirectory;

	public CsvDropRepository()
	{
		pluginDirectory = new File(RuneLite.RUNELITE_DIR, "taizurs-loot-logger");
	}

	public void initialize() throws IOException
	{
		if (!pluginDirectory.exists() && !pluginDirectory.mkdirs())
		{
			throw new IOException("Failed to create plugin directory.");
		}

		moveOldFileToLegacy();
	}

	/**
	 * Older versions kept one file with no account on it. We can't know whose loot that is,
	 * so we set it aside as "legacy" instead of guessing. Nothing is deleted or merged here.
	 */
	private void moveOldFileToLegacy() throws IOException
	{
		File oldFile = new File(pluginDirectory, OLD_FILE_NAME);

		if (!oldFile.exists())
		{
			return;
		}

		File legacyFile = getLegacyFile();

		if (legacyFile.exists())
		{
			// There's already unclaimed legacy loot waiting. Keep both instead of overwriting one.
			File extraFile = new File(pluginDirectory, "loot-log-legacy-" + System.currentTimeMillis() + ".csv");
			Files.move(oldFile.toPath(), extraFile.toPath());
			log.warn("Legacy loot file already existed, so the old loot log was kept as {}", extraFile.getName());
			return;
		}

		Files.move(oldFile.toPath(), legacyFile.toPath());
		log.info("Moved untagged loot log to {}", legacyFile.getName());
	}

	public Collection<DropTotal> load(long accountHash) throws IOException
	{
		File accountFile = getAccountFile(accountHash);

		if (!accountFile.exists())
		{
			// First time this account has been seen. Start empty.
			return new ArrayList<>();
		}

		return readFile(accountFile);
	}

	public void save(long accountHash, Collection<DropTotal> drops) throws IOException
	{
		writeFile(getAccountFile(accountHash), drops);
	}

	public boolean hasLegacyLoot() throws IOException
	{
		File legacyFile = getLegacyFile();
		return legacyFile.exists() && !readFile(legacyFile).isEmpty();
	}

	public Collection<DropTotal> loadLegacy() throws IOException
	{
		File legacyFile = getLegacyFile();

		if (!legacyFile.exists())
		{
			return new ArrayList<>();
		}

		return readFile(legacyFile);
	}

	/**
	 * Renames the legacy file instead of deleting it, so there's still a backup if it was
	 * claimed by the wrong account.
	 */
	public void markLegacyClaimed(long accountHash) throws IOException
	{
		File claimedFile = new File(pluginDirectory,
			"loot-log-legacy-claimed-" + accountHash + "-" + System.currentTimeMillis() + ".csv");
		Files.move(getLegacyFile().toPath(), claimedFile.toPath());
	}

	public void saveAccountName(long accountHash, String name) throws IOException
	{
		File accountsFile = new File(pluginDirectory, ACCOUNTS_FILE_NAME);
		Properties accounts = new Properties();

		if (accountsFile.exists())
		{
			try (Reader reader = Files.newBufferedReader(accountsFile.toPath(), StandardCharsets.UTF_8))
			{
				accounts.load(reader);
			}
		}

		String key = String.valueOf(accountHash);

		if (name.equals(accounts.getProperty(key)))
		{
			return;
		}

		accounts.setProperty(key, name);

		try (Writer writer = Files.newBufferedWriter(accountsFile.toPath(), StandardCharsets.UTF_8))
		{
			accounts.store(writer, "Account hash = latest RSN");
		}
	}

	private File getAccountFile(long accountHash)
	{
		return new File(pluginDirectory, "loot-log-" + accountHash + ".csv");
	}

	private File getLegacyFile()
	{
		return new File(pluginDirectory, LEGACY_FILE_NAME);
	}

	/**
	 * Writes to a temporary file first, then swaps it into place. If RuneLite closes or
	 * crashes mid-save, the old file is still intact instead of half-written.
	 */
	private void writeFile(File file, Collection<DropTotal> drops) throws IOException
	{
		Path target = file.toPath();
		Path temp = new File(pluginDirectory, file.getName() + ".tmp").toPath();

		try (BufferedWriter writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8))
		{
			writer.write(HEADER);
			writer.newLine();

			for (DropTotal drop : drops)
			{
				String row =
					drop.getItemId() + "," +
						escapeCsv(drop.getItemName()) + "," +
						drop.isTradeable() + "," +
						drop.getTotalQuantity() + "," +
						drop.getGePrice();
				writer.write(row);
				writer.newLine();
			}
		}

		try
		{
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		}
		catch (AtomicMoveNotSupportedException e)
		{
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private Collection<DropTotal> readFile(File file) throws IOException
	{
		Collection<DropTotal> loadedDrops = new ArrayList<>();

		try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8))
		{
			String line = reader.readLine(); // skip header

			while ((line = reader.readLine()) != null)
			{
				if (line.isBlank())
				{
					continue;
				}

				List<String> values = parseCsvLine(line);

				if (values.size() != 5)
				{
					log.warn("Skipping malformed loot log row: {}", line);
					continue;
				}

				try
				{
					int itemId = Integer.parseInt(values.get(0));
					String itemName = values.get(1);
					boolean tradeable = Boolean.parseBoolean(values.get(2));
					long totalQuantity = Long.parseLong(values.get(3));
					long gePrice = Long.parseLong(values.get(4));

					loadedDrops.add(new DropTotal(itemId, itemName, tradeable, totalQuantity, gePrice));
				}
				catch (NumberFormatException e)
				{
					log.warn("Skipping malformed loot log row: {}", line);
				}
			}
		}

		return loadedDrops;
	}

	private String escapeCsv(String value)
	{
		return "\"" + value.replace("\"", "\"\"") + "\"";
	}

	private List<String> parseCsvLine(String line)
	{
		List<String> values = new ArrayList<>();
		StringBuilder currentValue = new StringBuilder();
		boolean insideQuotes = false;

		for (int i = 0; i < line.length(); i++)
		{
			char character = line.charAt(i);

			if (character == '"')
			{
				if (insideQuotes
					&& i + 1 < line.length()
					&& line.charAt(i + 1) == '"')
				{
					currentValue.append('"');
					i++;
				}
				else
				{
					insideQuotes = !insideQuotes;
				}
			}
			else if (character == ',' && !insideQuotes)
			{
				values.add(currentValue.toString());
				currentValue.setLength(0);
			}
			else
			{
				currentValue.append(character);
			}
		}

		values.add(currentValue.toString());
		return values;
	}
}
