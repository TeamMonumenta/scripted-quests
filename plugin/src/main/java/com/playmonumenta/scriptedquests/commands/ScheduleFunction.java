package com.playmonumenta.scriptedquests.commands;

import com.playmonumenta.scriptedquests.Plugin;
import com.playmonumenta.scriptedquests.utils.CommandArgument;
import com.playmonumenta.scriptedquests.utils.MMLog;
import com.playmonumenta.scriptedquests.utils.NmsUtils;
import dev.jorel.commandapi.CommandAPI;
import dev.jorel.commandapi.CommandAPICommand;
import dev.jorel.commandapi.CommandPermission;
import dev.jorel.commandapi.arguments.FunctionArgument;
import dev.jorel.commandapi.arguments.LiteralArgument;
import dev.jorel.commandapi.arguments.TimeArgument;
import dev.jorel.commandapi.wrappers.FunctionWrapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ProxiedCommandSender;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.Nullable;

public class ScheduleFunction {
	private abstract static class DelayedAction implements Comparable<DelayedAction> {
		protected final int mTargetTick;
		private final long mSequence;
		private boolean mCancelled = false;

		@Override
		public int compareTo(DelayedAction other) {
			int result = Integer.compare(mTargetTick, other.mTargetTick);
			return result != 0 ? result : Long.compare(mSequence, other.mSequence);
		}

		private DelayedAction(int targetTick, long sequence) {
			mTargetTick = targetTick;
			mSequence = sequence;
		}

		protected boolean isCancelled() {
			return mCancelled;
		}

		protected void setCancelled() {
			mCancelled = true;
		}

		protected abstract void run();
	}

	private static class DelayedFunction extends DelayedAction {
		private final Object mSenderKey;
		private final FunctionWrapper mFunction;

		private DelayedFunction(int ticksDelay, long sequence, Object senderKey, FunctionWrapper functionIn) {
			super(ticksDelay, sequence);
			mSenderKey = senderKey;
			mFunction = functionIn;
		}

		@Override
		protected void run() {
			if (isCancelled()) {
				return;
			}
			mFunction.run();
		}

		@Override
		public String toString() {
			return "DelayedFunction{" +
				       "mSenderKey=" + mSenderKey +
				       "mFunction=" + mFunction.getKey() +
				       '}';
		}
	}

	private static class DelayedCommand extends DelayedAction {
		private final CommandSender mSender;
		private final String mCommand;

		private DelayedCommand(int ticksDelay, long sequence, CommandSender sender, String command) {
			super(ticksDelay, sequence);
			mSender = sender;
			mCommand = command;
		}

		@Override
		protected void run() {
			if (isCancelled()) {
				return;
			}
			CommandSender sender = mSender;
			if (sender instanceof ProxiedCommandSender) {
				sender = ((ProxiedCommandSender) sender).getCallee();
			}
			NmsUtils.getVersionAdapter().runConsoleCommandSilently(sender instanceof Entity ? "execute as " + ((Entity) sender).getUniqueId() + " at @s run " + mCommand : mCommand);
		}

		@Override
		public String toString() {
			return "DelayedCommand{" +
				       "mSender=" + mSender +
				       ", mCommand='" + mCommand + '\'' +
				       '}';
		}
	}

	private class SenderDelayedTasks {
		private final Map<NamespacedKey, PriorityQueue<DelayedFunction>> mDelayedFunctions = new HashMap<>();

		// Monumenta add mode does not cancel any scheduled functions for this sender
		protected void addDelayedFunction(DelayedFunction delayedFunction) {
			NamespacedKey key = delayedFunction.mFunction.getKey();
			PriorityQueue<DelayedFunction> functionQueue = mDelayedFunctions.computeIfAbsent(key, k -> new PriorityQueue<>());
			functionQueue.add(delayedFunction);
		}

		// Vanilla append mode cancels functions scheduled on the same tick or earlier before scheduling
		protected void appendDelayedFunction(DelayedFunction delayedFunction) {
			NamespacedKey key = delayedFunction.mFunction.getKey();
			int targetTick = delayedFunction.mTargetTick;
			PriorityQueue<DelayedFunction> functions = mDelayedFunctions.get(key);
			if (functions != null) {
				functions.removeIf(testFunction -> {
					if (testFunction.mTargetTick > targetTick) {
						return false;
					}
					cancel(testFunction);
					return true;
				});
			}
			addDelayedFunction(delayedFunction);
		}

		// Vanilla replace mode cancels all before scheduling
		protected void replaceDelayedFunction(DelayedFunction delayedFunction) {
			NamespacedKey key = delayedFunction.mFunction.getKey();
			clearDelayedFunction(key);
			addDelayedFunction(delayedFunction);
		}

		protected void removeDelayedFunction(DelayedFunction delayedFunction) {
			NamespacedKey key = delayedFunction.mFunction.getKey();

			PriorityQueue<DelayedFunction> functionQueue = mDelayedFunctions.get(key);
			if (functionQueue == null) {
				return;
			}

			functionQueue.remove(delayedFunction);
			if (functionQueue.isEmpty()) {
				mDelayedFunctions.remove(key);
			}
		}

		protected int clearDelayedFunction(NamespacedKey namespacedKey) {
			PriorityQueue<DelayedFunction> functionQueue = mDelayedFunctions.remove(namespacedKey);
			if (functionQueue == null) {
				return 0;
			}

			for (DelayedFunction function : functionQueue) {
				cancel(function);
			}
			return functionQueue.size();
		}

		protected boolean isEmpty() {
			return mDelayedFunctions.isEmpty();
		}

		private void cancel(DelayedFunction function) {
			function.setCancelled();
			mActions.remove(function);
		}
	}

	private record BlockKey(UUID world, int x, int y, int z) {
	}

	private final PriorityQueue<DelayedAction> mActions = new PriorityQueue<>();
	private final Map<Object, SenderDelayedTasks> mSenderDelayedTasks = new HashMap<>();
	private final Plugin mPlugin;
	private @Nullable Integer mTaskId = null;
	private long mNextSequence = 0;
	private final Runnable mRunnable = new Runnable() {
		// Re-use the same temporary list each iteration
		private final List<DelayedAction> mActionsToRun = new ArrayList<>();

		@Override
		public void run() {
			int currentTick = Bukkit.getCurrentTick();
			while (!mActions.isEmpty() && mActions.peek().mTargetTick <= currentTick) {
				DelayedAction entry = mActions.poll();
				mActionsToRun.add(entry);
				if (entry instanceof DelayedFunction delayedFunction) {
					Object senderKey = delayedFunction.mSenderKey;
					SenderDelayedTasks senderDelayedTasks = mSenderDelayedTasks.get(senderKey);
					if (senderDelayedTasks == null) {
						MMLog.warning("[ScheduleFunction] Somehow running a delayed function for an unregistered sender");
					} else {
						senderDelayedTasks.removeDelayedFunction(delayedFunction);
						if (senderDelayedTasks.isEmpty()) {
							mSenderDelayedTasks.remove(senderKey);
						}
					}
				}
				MMLog.debug("Preparing to run " + entry);
			}

			for (DelayedAction entry : mActionsToRun) {
				entry.run();
			}
			mActionsToRun.clear();

			if (mActions.isEmpty()) {
				Bukkit.getScheduler().cancelTask(mTaskId);
				mTaskId = null;
			}
		}
	};

	public ScheduleFunction(Plugin plugin) {
		mPlugin = plugin;

		/* Unregister the default /schedule command */
		try {
			CommandAPI.unregister("schedule");
		} catch (Exception e) {
			MMLog.severe("Failed to unregister /schedule", e);
		}

		FunctionArgument functionArg = new FunctionArgument("function");
		CommandArgument commandArg = new CommandArgument("cmd");
		TimeArgument timeArg = new TimeArgument("time");

		new CommandAPICommand("schedule")
			.withPermission(CommandPermission.fromString("scriptedquests.schedulefunction"))
			.withSubcommand(
				new CommandAPICommand("command")
					.withArguments(timeArg)
					.withArguments(commandArg)
					.executes((sender, args) -> {
						return addDelayedCommand(sender, args.getByArgument(commandArg), args.getByArgument(timeArg));
					}))
			.withSubcommand(
				new CommandAPICommand("function")
					.withArguments(functionArg)
					.withArguments(timeArg)
					.executes((sender, args) -> {
						return addDelayedFunction(sender, args.getByArgument(functionArg), args.getByArgument(timeArg));
					}))
			.withSubcommand(
				new CommandAPICommand("function")
					.withArguments(functionArg)
					.withArguments(timeArg)
					.withArguments(new LiteralArgument("add"))
					.executes((sender, args) -> {
						return addDelayedFunction(sender, args.getByArgument(functionArg), args.getByArgument(timeArg));
					}))
			.withSubcommand(
				new CommandAPICommand("function")
					.withArguments(functionArg)
					.withArguments(timeArg)
					.withArguments(new LiteralArgument("append"))
					.executes((sender, args) -> {
						return appendDelayedFunction(sender, args.getByArgument(functionArg), args.getByArgument(timeArg));
					}))
			.withSubcommand(
				new CommandAPICommand("function")
					.withArguments(functionArg)
					.withArguments(timeArg)
					.withArguments(new LiteralArgument("replace"))
					.executes((sender, args) -> {
						return replaceDelayedFunction(sender, args.getByArgument(functionArg), args.getByArgument(timeArg));
					}))
			.withSubcommand(
				new CommandAPICommand("clear")
					.withArguments(functionArg)
					.executes((sender, args) -> {
						return clearDelayedFunction(sender, args.getByArgument(functionArg));
					}))
			.register();
	}

	/* Replace, append and clear act on the functions of whoever they run as, which outlives the sender object */
	private static Object senderKey(CommandSender sender) {
		CommandSender callee = sender instanceof ProxiedCommandSender proxied ? proxied.getCallee() : sender;
		if (callee instanceof Entity entity) {
			return entity.getUniqueId();
		}
		if (callee instanceof BlockCommandSender blockSender) {
			Block block = blockSender.getBlock();
			return new BlockKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
		}
		return callee;
	}

	private int getTargetTick(int ticksDelay) {
		return ticksDelay + Bukkit.getCurrentTick();
	}

	private void addDelayedAction(DelayedAction action) {
		mActions.add(action);

		if (mTaskId == null) {
			mTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(mPlugin, mRunnable, 0, 1);
		}
	}

	private int addDelayedFunction(CommandSender sender, FunctionWrapper[] functions, int ticks) {
		int targetTick = getTargetTick(ticks);
		Object senderKey = senderKey(sender);
		SenderDelayedTasks senderDelayedTasks = mSenderDelayedTasks.computeIfAbsent(senderKey, k -> new SenderDelayedTasks());
		for (FunctionWrapper function : functions) {
			DelayedFunction delayedFunction = new DelayedFunction(targetTick, mNextSequence++, senderKey, function);
			senderDelayedTasks.addDelayedFunction(delayedFunction);
			addDelayedAction(delayedFunction);
		}
		return targetTick;
	}

	private int addDelayedCommand(CommandSender sender, String command, int ticks) {
		int targetTick = getTargetTick(ticks);
		addDelayedAction(new DelayedCommand(targetTick, mNextSequence++, sender, command));
		return targetTick;
	}

	private int appendDelayedFunction(CommandSender sender, FunctionWrapper[] functions, int ticks) {
		int targetTick = getTargetTick(ticks);
		Object senderKey = senderKey(sender);
		SenderDelayedTasks senderDelayedTasks = mSenderDelayedTasks.computeIfAbsent(senderKey, k -> new SenderDelayedTasks());
		for (FunctionWrapper function : functions) {
			DelayedFunction delayedFunction = new DelayedFunction(targetTick, mNextSequence++, senderKey, function);
			senderDelayedTasks.appendDelayedFunction(delayedFunction);
			addDelayedAction(delayedFunction);
		}
		return targetTick;
	}

	private int replaceDelayedFunction(CommandSender sender, FunctionWrapper[] functions, int ticks) {
		int targetTick = getTargetTick(ticks);
		Object senderKey = senderKey(sender);
		SenderDelayedTasks senderDelayedTasks = mSenderDelayedTasks.computeIfAbsent(senderKey, k -> new SenderDelayedTasks());
		for (FunctionWrapper function : functions) {
			DelayedFunction delayedFunction = new DelayedFunction(targetTick, mNextSequence++, senderKey, function);
			senderDelayedTasks.replaceDelayedFunction(delayedFunction);
			addDelayedAction(delayedFunction);
		}
		return targetTick;
	}

	private int clearDelayedFunction(CommandSender sender, FunctionWrapper[] functions) {
		int cleared = 0;
		Object senderKey = senderKey(sender);
		SenderDelayedTasks senderDelayedTasks = mSenderDelayedTasks.get(senderKey);
		if (senderDelayedTasks != null) {
			for (FunctionWrapper function : functions) {
				cleared += senderDelayedTasks.clearDelayedFunction(function.getKey());
			}
			if (senderDelayedTasks.isEmpty()) {
				mSenderDelayedTasks.remove(senderKey);
			}
		}
		return cleared;
	}

	/* Run all the remaining commands now, even though they are scheduled for later */
	public void cancel() {
		PriorityQueue<DelayedAction> remaining = new PriorityQueue<>(mActions);
		while (!remaining.isEmpty()) {
			// Note that these functions might add more functions... but there's nothing we can do about that
			remaining.poll().run();
		}
		mActions.clear();

		if (mTaskId != null) {
			Bukkit.getScheduler().cancelTask(mTaskId);
		}
	}
}
