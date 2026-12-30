package com.playmonumenta.scriptedquests.managers;

import com.playmonumenta.scriptedquests.Plugin;
import com.playmonumenta.scriptedquests.utils.MMLog;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Bukkit;
import org.bukkit.SoundCategory;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.intellij.lang.annotations.Subst;
import org.jetbrains.annotations.Nullable;

public class SongManager {
	public static class Song {
		public final String mSongPath;
		public final SoundCategory mCategory;
		public long mSongDuration;
		public boolean mIsLoop;
		public float mVolume;
		public float mPitch;
		public boolean mStopOnDeath;

		public Song(String path, SoundCategory category, double durationSeconds, boolean isLoop, float volume, float pitch) {
			this(path, category, durationSeconds, isLoop, volume, pitch, false);
		}

		public Song(String path, SoundCategory category, double durationSeconds, boolean isLoop, float volume, float pitch, boolean stopOnDeath) {
			mSongPath = path;
			mCategory = category;
			mSongDuration = (long) (1000.0f * durationSeconds);
			mIsLoop = isLoop;
			mVolume = volume;
			mPitch = pitch;
			mStopOnDeath = stopOnDeath;
		}

		public boolean equalsSong(Song song) {
			return mIsLoop == song.mIsLoop
				&& mStopOnDeath == song.mStopOnDeath
				&& mSongDuration == song.mSongDuration
				&& mVolume == song.mVolume
				&& mPitch == song.mPitch
				&& mCategory.equals(song.mCategory)
				&& mSongPath.equals(song.mSongPath);
		}

		@Subst("minecraft:block.note_block.harp")
		public String songPath() {
			return mSongPath;
		}
	}

	private static class PlayerState implements Runnable {
		private static final ZoneId TIMEZONE = ZoneOffset.UTC;

		private final UUID mPlayerId;
		private final AtomicBoolean mIsRunning = new AtomicBoolean(false);
		private @Nullable ScheduledFuture<?> mCurrentlyScheduled = null;
		private @Nullable Song mNow = null;
		private @Nullable Song mNext = null;
		private LocalDateTime mNextTime = LocalDateTime.MAX;
		private LocalDateTime mLoginFixExpiry;

		public PlayerState(UUID playerId) {
			mPlayerId = playerId;
			showDebugStr(() -> "song state created at " + LocalDateTime.now(TIMEZONE));
			mLoginFixExpiry = LocalDateTime.now(TIMEZONE).plus(Plugin.getInstance().getMusicLoginFixMillis(), ChronoUnit.MILLIS);
		}

		protected void updateLoginFixExpiry() {
			showDebugStr(() -> "logged in at " + LocalDateTime.now(TIMEZONE));
			mLoginFixExpiry = LocalDateTime.now(TIMEZONE).plus(Plugin.getInstance().getMusicLoginFixMillis(), ChronoUnit.MILLIS);
			showDebugStr(() -> "login fix rescheduled for " + mLoginFixExpiry);
		}

		private void playNow() {
			LocalDateTime now = LocalDateTime.now(TIMEZONE);
			showDebugStr(() -> "attempting to play a song at " + now);
			if (now.isBefore(mLoginFixExpiry)) {
				showDebugStr(() -> "too early, will retry at " + mLoginFixExpiry);
				mIsRunning.set(false);
				reschedule();
				return;
			}

			Player player = Bukkit.getPlayer(mPlayerId);
			if (player == null) {
				showDebugStr(() -> "player not logged in, cancelling");
				cancelNext();
				cancelNow();
				mIsRunning.set(false);
				return;
			}

			if (millisToRefresh() <= 0) {
				cancelNow();
			}

			if (mNow != null) {
				// Another command started this song after the timer went off
				showDebugStr(() -> "song is already playing");
				mIsRunning.set(false);
				return;
			}

			if (mNext == null) {
				showDebugStr(() -> "no song to play at " + now);
				mIsRunning.set(false);
				return;
			}
			mNow = mNext;
			if (!mNext.mIsLoop) {
				mNext = null;
			}

			mNextTime = LocalDateTime.now(TIMEZONE).plus(mNow.mSongDuration, ChronoUnit.MILLIS);
			Key key = Key.key(mNow.songPath());
			showDebugStr(() -> "is being played music at " + LocalDateTime.now(TIMEZONE) + " (" + key + ")");
			Sound sound = Sound.sound(key, mNow.mCategory.soundSource(), mNow.mVolume, mNow.mPitch);
			// If the same song is already playing, stop it - though this should have already happened
			player.stopSound(sound);
			player.playSound(sound, player);
			mIsRunning.set(false);
			reschedule();
		}

		public void playNow(Song song) {
			showDebugStr(() -> "playNow(" + song.songPath() + ")");
			cancelNext();
			if (mNow != null && !mNow.equalsSong(song)) {
				cancelNow();
			}
			playNext(song);
		}

		public void cancelNow() {
			showDebugStr(() -> "cancelNow()");
			if (mNow == null) {
				return;
			}

			cancelSchedule();
			Player player = Bukkit.getPlayer(mPlayerId);
			if (player != null) {
				player.stopSound(mNow.mSongPath, mNow.mCategory);
			}
			mNow = null;
			mNextTime = LocalDateTime.MAX;
		}

		public void playNext(Song song) {
			showDebugStr(() -> "playNext(" + song.songPath() + ")");
			mNext = song;
			if (mNow == null || millisToRefresh() <= 0) {
				playNow();
			}
		}

		public void cancelNext() {
			showDebugStr(() -> "cancelNext()");
			mNext = null;
		}

		public @Nullable Song currentSong() {
			return mNow;
		}

		public @Nullable Song nextSong() {
			return mNext;
		}

		public long millisToRefresh() {
			showDebugStr(() -> "millisToRefresh()");
			LocalDateTime now = LocalDateTime.now(TIMEZONE);

			if (now.isBefore(mLoginFixExpiry)) {
				long result = now.until(mLoginFixExpiry, ChronoUnit.MILLIS);
				showDebugStr(() -> "millisToRefresh(): " + result + " (login fix expiry)");
				return result;
			}

			if (mNow == null && mNext != null) {
				showDebugStr(() -> "millisToRefresh(): 0 (nothing is playing and a song is waiting)");
				return 0L;
			}

			if (now.isAfter(mNextTime)) {
				showDebugStr(() -> "millisToRefresh(): 0 (now is after mNextTime)");
				return 0L;
			}

			try {
				long result = now.until(mNextTime, ChronoUnit.MILLIS);
				showDebugStr(() -> "millisToRefresh(): " + result + " (now until mNextTime)");
				return result;
			} catch (ArithmeticException ignored) {
				showDebugStr(() -> "millisToRefresh(): Long.MAX_VALUE (now until mNextTime, but very far in the future)");
				return Long.MAX_VALUE;
			}
		}

		@Override
		public void run() {
			showDebugStr(() -> "run()");
			if (mIsRunning.getAndSet(true)) {
				// Was already running - let the other instance have control
				showDebugStr(() -> "run(): Already running");
				return;
			}
			long millis = millisToRefresh();
			if (millis <= 0) {
				showDebugStr(() -> "run(): Scheduling playNow()");
				new BukkitRunnable() {
					@Override
					public void run() {
						playNow();
					}
				}.runTask(Plugin.getInstance());
			} else {
				showDebugStr(() -> "run(): Too early, rescheduling");
				mIsRunning.set(false);
				reschedule();
			}
		}

		private void reschedule() {
			if (mIsRunning.get()) {
				showDebugStr(() -> "reschedule(): Already running, do not reschedule");
				return;
			}
			if (mCurrentlyScheduled != null) {
				showDebugStr(() -> "reschedule(): Already scheduled, cancelling existing schedule");
				mCurrentlyScheduled.cancel(false);
			}
			long millis = millisToRefresh();
			if (millis > -100 && millis < 0) {
				// Failsafe for recently missed events
				long finalMillis = millis;
				showDebugStr(() -> "reschedule(): Deadline missed by " + finalMillis + " millis, treating as 0");
				millis = 0;
			}
			if (millis >= 0 && millis < Long.MAX_VALUE) {
				long finalMillis = millis;
				showDebugStr(() -> "reschedule(): Rescheduled to " + finalMillis + " millis in the future");
				mCurrentlyScheduled = mRealTimePool.schedule(this, finalMillis, TimeUnit.of(ChronoUnit.MILLIS));
			} else {
				showDebugStr(() -> "reschedule(): Time is either < 0 or Long.MAX_VALUE, not rescheduling");
				mCurrentlyScheduled = null;
			}
		}

		private void cancelSchedule() {
			showDebugStr(() -> "cancelSchedule()");
			if (mCurrentlyScheduled != null) {
				mCurrentlyScheduled.cancel(false);
				mCurrentlyScheduled = null;
			}
		}

		private void showDebugStr(Supplier<String> msg) {
			MMLog.debug(() -> {
				Player player = Bukkit.getPlayer(mPlayerId);
				String debugStr = player == null ? mPlayerId.toString() : (mPlayerId + ": " + player.getName());
				return "[SongManager] " + debugStr + " " + msg.get();
			});
		}
	}

	private static final ScheduledThreadPoolExecutor mRealTimePool = new ScheduledThreadPoolExecutor(1);
	private static final ConcurrentMap<UUID, PlayerState> mPlayerStates = new ConcurrentHashMap<>();

	static {
		mRealTimePool.setRemoveOnCancelPolicy(true);
	}

	public static int playSong(Collection<Player> players, Song song, boolean playNow) {
		for (Player player : players) {
			playSong(player, song, playNow);
		}
		return players.size();
	}

	public static void playSong(Player player, Song song, boolean playNow) {
		UUID playerId = player.getUniqueId();
		PlayerState state = mPlayerStates.computeIfAbsent(playerId, PlayerState::new);
		if (playNow) {
			state.playNow(song);
		} else {
			state.playNext(song);
		}
	}

	public static int stopSong(Collection<Player> players, boolean cancelNow) {
		int count = 0;
		for (Player player : players) {
			if (stopSong(player, cancelNow)) {
				++count;
			}
		}
		return count;
	}

	public static boolean stopSong(Player player, boolean cancelNow) {
		PlayerState state = mPlayerStates.get(player.getUniqueId());
		if (state == null) {
			return false;
		}
		state.cancelNext();
		if (cancelNow) {
			state.cancelNow();
		}
		return true;
	}

	public static @Nullable Song getCurrentSong(Player player) {
		PlayerState state = mPlayerStates.get(player.getUniqueId());
		if (state == null) {
			return null;
		}
		return state.currentSong();
	}

	public static @Nullable Song getNextSong(Player player) {
		PlayerState state = mPlayerStates.get(player.getUniqueId());
		if (state == null) {
			return null;
		}
		return state.nextSong();
	}

	public static void playSongWhile(Collection<Player> players, Song song, boolean playNow, BooleanSupplier shouldPlay, boolean cancelNow, int cancelDelay, int checkInterval) {
		Collection<Player> songPlayers = new ArrayList<>(players);
		if (shouldPlay.getAsBoolean()) {
			playSong(songPlayers, song, playNow);

			new BukkitRunnable() {
				@Override
				public void run() {
					// Remove players whose song was canceled by something else
					songPlayers.removeIf(p -> {
						Song current = getCurrentSong(p);
						return current == null || !song.equalsSong(current);
					});

					if (songPlayers.isEmpty()) {
						this.cancel();
						return;
					}

					if (!shouldPlay.getAsBoolean()) {
						Bukkit.getScheduler().runTaskLater(Plugin.getInstance(), () -> stopSong(songPlayers, cancelNow), cancelDelay);
						this.cancel();
					}
				}
			}.runTaskTimer(Plugin.getInstance(), checkInterval, checkInterval);
		}
	}

	public static void playSongWhile(Player player, Song song, boolean playNow, BooleanSupplier shouldPlay, boolean cancelNow, int cancelDelay, int checkInterval) {
		playSongWhile(List.of(player), song, playNow, shouldPlay, cancelNow, cancelDelay, checkInterval);
	}

	public static void playBossSong(Collection<Player> players, Song song, boolean playNow, LivingEntity boss, boolean cancelNow, int cancelDelay, int checkInterval) {
		playSongWhile(players, song, playNow, () -> boss.isValid() && !boss.isDead(), cancelNow, cancelDelay, checkInterval);
	}

	public static void playBossSong(Player player, Song song, boolean playNow, LivingEntity boss, boolean cancelNow, int cancelDelay, int checkInterval) {
		playBossSong(List.of(player), song, playNow, boss, cancelNow, cancelDelay, checkInterval);
	}

	public static void onLogin(Player player) {
		PlayerState state = mPlayerStates.computeIfAbsent(player.getUniqueId(), PlayerState::new);
		state.updateLoginFixExpiry();
	}

	public static void onLogout(Player player) {
		PlayerState state = mPlayerStates.remove(player.getUniqueId());
		if (state != null) {
			state.cancelNext();
			state.cancelNow();
		}
	}

	public static void onDeath(Player player) {
		UUID uuid = player.getUniqueId();
		PlayerState state = mPlayerStates.get(uuid);
		if (state != null && state.mNow != null && state.mNow.mStopOnDeath) {
			mPlayerStates.remove(uuid);
			state.cancelNext();
			state.cancelNow();
		}
	}
}
