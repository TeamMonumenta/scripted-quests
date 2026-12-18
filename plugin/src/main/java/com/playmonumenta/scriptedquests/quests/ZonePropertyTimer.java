package com.playmonumenta.scriptedquests.quests;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.ParseResults;
import com.playmonumenta.scriptedquests.utils.JsonUtils;
import com.playmonumenta.scriptedquests.utils.NmsUtils;
import java.util.Set;

/*
 * A command that runs every N ticks in each world where at least one player is in a
 * zone with the owning property. The offset is assigned when the files are loaded so
 * that timers with the same period do not all fire on the same tick.
 */
public class ZonePropertyTimer {
	private static final Set<String> KNOWN_KEYS = Set.of("period", "command");

	private final int mPeriod;
	private final String mCommand;
	private int mOffset = 0;

	private ZonePropertyTimer(int period, String command) {
		mPeriod = period;
		mCommand = command;
	}

	public static ZonePropertyTimer fromJson(JsonElement jsonElement) throws Exception {
		JsonObject jsonObject = jsonElement.getAsJsonObject();
		if (jsonObject == null) {
			throw new Exception("Timer entry must be an object");
		}

		for (String key : jsonObject.keySet()) {
			if (!KNOWN_KEYS.contains(key)) {
				throw new Exception("Unknown timer key: " + key);
			}
		}

		int period = JsonUtils.getInt(jsonObject, "period");
		if (period <= 0) {
			throw new Exception("Timer period must be positive");
		}

		String command = JsonUtils.getString(jsonObject, "command");
		if (command.startsWith("/")) {
			command = command.substring(1);
		}
		if (command.isEmpty()) {
			throw new Exception("Timer command may not be empty");
		}

		ParseResults<?> pr = NmsUtils.getVersionAdapter().parseCommand(command);
		if (pr != null && pr.getReader().canRead()) {
			throw new Exception("Invalid command: '" + command + "'");
		}

		return new ZonePropertyTimer(period, command);
	}

	public int getPeriod() {
		return mPeriod;
	}

	public String getCommand() {
		return mCommand;
	}

	public int getOffset() {
		return mOffset;
	}

	public void setOffset(int offset) {
		mOffset = offset;
	}
}
