package com.playmonumenta.scriptedquests.managers;

import com.playmonumenta.common.event.ZonePropertyChangeEvent;
import com.playmonumenta.common.zones.Zone;
import com.playmonumenta.common.zones.ZoneFragment;
import com.playmonumenta.common.zones.ZoneManager;
import com.playmonumenta.scriptedquests.Plugin;
import com.playmonumenta.scriptedquests.quests.QuestDeath;
import com.playmonumenta.scriptedquests.quests.QuestLogin;
import com.playmonumenta.scriptedquests.quests.ZoneProperty;
import com.playmonumenta.scriptedquests.quests.ZoneTimer;
import com.playmonumenta.scriptedquests.utils.NmsUtils;
import com.playmonumenta.scriptedquests.utils.QuestUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.Nullable;

/*
 * Loads zone_properties files and dispatches everything they declare.
 *
 * Enter and exit are routed by (namespace, name) from the zone property change event.
 * Death and login rules are evaluated in two groups: the unscoped rules in death and login,
 * which apply everywhere, and the rules of the properties that are active at the player's
 * location. Both groups are ordered by priority, then by namespace, property name and array
 * index. Death stops at the first match, login runs every match.
 */
public class ZonePropertyManager implements Listener {
	private record PropertyKey(String namespace, String name) {
	}

	private record TimerKey(PropertyKey property, int index) {
	}

	private record WorldTimerKey(UUID worldId, TimerKey timer) {
	}

	private static final class TimerEntry {
		private final TimerKey mKey;
		private final ZoneTimer mTimer;

		private TimerEntry(TimerKey key, ZoneTimer timer) {
			mKey = key;
			mTimer = timer;
		}
	}

	private final Plugin mPlugin;
	private final Map<String, Map<String, ZoneProperty>> mZoneProperties = new HashMap<>();
	private final Map<PropertyKey, Set<UUID>> mActiveWorlds = new HashMap<>();
	private final List<QuestDeath> mUnscopedDeaths = new ArrayList<>();
	private final List<QuestLogin> mUnscopedLogins = new ArrayList<>();
	private final List<TimerEntry> mTimers = new ArrayList<>();
	private final Map<WorldTimerKey, Integer> mTimerOffsets = new HashMap<>();
	private final Map<Integer, Integer> mNextOffsets = new HashMap<>();
	private long mTick = 0;

	public ZonePropertyManager(Plugin plugin) {
		mPlugin = plugin;
		new BukkitRunnable() {
			@Override
			public void run() {
				tickTimers();
			}
		}.runTaskTimer(plugin, 0, 1);
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
	public void zonePropertyChangeEvent(ZonePropertyChangeEvent event) {
		Player player = event.getPlayer();
		String rawProperty = event.getProperty();
		boolean isRemoval = rawProperty.startsWith("!");
		String propertyName = isRemoval ? rawProperty.substring(1) : rawProperty;
		String namespaceName = event.getNamespaceName();

		ZoneProperty property = lookup(namespaceName, propertyName);
		if (property == null) {
			return;
		}

		if (isRemoval) {
			property.changeExitEvent(mPlugin, player);
		} else {
			if (!property.getTimers().isEmpty()) {
				addActiveWorld(namespaceName, propertyName, player.getWorld().getUID());
			}
			property.changeEnterEvent(mPlugin, player);
		}
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerJoinEvent(PlayerJoinEvent event) {
		refreshActiveProperties(event.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerChangedWorldEvent(PlayerChangedWorldEvent event) {
		refreshActiveProperties(event.getPlayer());
	}

	/* Returns true if a rule matched, false otherwise */
	public boolean deathEvent(Plugin plugin, PlayerDeathEvent event) {
		List<QuestDeath> candidates = withActiveRules(event.getEntity(), mUnscopedDeaths, ZoneProperty::getDeaths);
		candidates.sort(Comparator.comparingInt(QuestDeath::getPriority));

		for (QuestDeath death : candidates) {
			if (death.deathEvent(plugin, event)) {
				return true;
			}
		}

		return false;
	}

	/* Returns true if any rule matched, false otherwise */
	public boolean loginEvent(Plugin plugin, PlayerJoinEvent event) {
		boolean isSuccess = false;
		List<QuestLogin> candidates = withActiveRules(event.getPlayer(), mUnscopedLogins, ZoneProperty::getLogins);
		candidates.sort(Comparator.comparingInt(QuestLogin::getPriority));

		for (QuestLogin login : candidates) {
			if (login.loginEvent(plugin, event)) {
				isSuccess = true;
			}
		}

		return isSuccess;
	}

	/* If sender is non-null, it will be sent debugging information */
	public void reload(Plugin plugin, @Nullable CommandSender sender) {
		mZoneProperties.clear();

		QuestUtils.loadScriptedQuests(plugin, "zone_properties", sender, (object) -> {
			ZoneProperty property = new ZoneProperty(object);
			String namespaceName = property.getNamespaceName();
			String name = property.getName();

			Map<String, ZoneProperty> namespace = mZoneProperties.computeIfAbsent(namespaceName, key -> new HashMap<>());
			ZoneProperty existingProperty = namespace.get(name);
			if (existingProperty != null) {
				existingProperty.addFromOther(plugin, property);
			} else {
				namespace.put(name, property);
			}

			return name + ":" + property.getComponentCount();
		});

		rebuildTimers();
		mActiveWorlds.clear();
		for (Player player : Bukkit.getOnlinePlayers()) {
			refreshActiveProperties(player);
		}
		rebuildUnscoped(plugin, sender);
	}

	/*
	 * Rules that are not tied to a property stay in the death and login folders. They are
	 * candidates just like property rules: they fire on their own prerequisites alone.
	 */
	private void loadUnscopedRules(Plugin plugin, @Nullable CommandSender sender) {
		QuestUtils.loadScriptedQuests(plugin, "death", sender, (object) -> {
			mUnscopedDeaths.add(new QuestDeath(object));
			return null;
		});

		QuestUtils.loadScriptedQuests(plugin, "login", sender, (object) -> {
			mUnscopedLogins.add(new QuestLogin(object));
			return null;
		});
	}

	private void rebuildUnscoped(Plugin plugin, @Nullable CommandSender sender) {
		mUnscopedDeaths.clear();
		mUnscopedLogins.clear();

		loadUnscopedRules(plugin, sender);
	}

	/*
	 * Returns the unscoped rules followed by the rules of every property that is active at
	 * the player's location. The zone tree resolves the location once and returns the
	 * winning zone of each namespace, so an eclipsed zone never contributes.
	 */
	private <T> List<T> withActiveRules(Player player, List<T> unscoped, Function<ZoneProperty, List<T>> rules) {
		List<T> candidates = new ArrayList<>(unscoped);

		ZoneFragment fragment = ZoneManager.getInstance().getZoneFragment(player.getLocation());
		if (fragment == null) {
			return candidates;
		}

		Map<String, Zone> zones = new TreeMap<>(fragment.getParents(player.getWorld()));
		for (Map.Entry<String, Zone> zone : zones.entrySet()) {
			List<String> names = new ArrayList<>(zone.getValue().getProperties());
			names.sort(Comparator.naturalOrder());

			for (String name : names) {
				ZoneProperty property = lookup(zone.getKey(), name);
				if (property != null) {
					candidates.addAll(rules.apply(property));
				}
			}
		}

		return candidates;
	}

	public Map<String, Map<String, ZoneProperty>> getZoneProperties() {
		return Collections.unmodifiableMap(mZoneProperties);
	}

	private void rebuildTimers() {
		mTimers.clear();
		Set<TimerKey> currentKeys = new HashSet<>();

		List<String> namespaceNames = new ArrayList<>(mZoneProperties.keySet());
		Collections.sort(namespaceNames);
		for (String namespaceName : namespaceNames) {
			Map<String, ZoneProperty> namespace = mZoneProperties.get(namespaceName);
			if (namespace == null) {
				continue;
			}
			List<String> propertyNames = new ArrayList<>(namespace.keySet());
			Collections.sort(propertyNames);
			for (String propertyName : propertyNames) {
				ZoneProperty property = namespace.get(propertyName);
				if (property == null) {
					continue;
				}
				PropertyKey propertyKey = new PropertyKey(namespaceName, propertyName);
				int index = 0;
				for (ZoneTimer timer : property.getTimers()) {
					TimerKey timerKey = new TimerKey(propertyKey, index++);
					currentKeys.add(timerKey);
					mTimers.add(new TimerEntry(timerKey, timer));
				}
			}
		}

		mTimerOffsets.keySet().removeIf(key -> !currentKeys.contains(key.timer()));
	}

	/*
	 * Timers run once per period per world while at least one player in that world is in
	 * a zone with the owning property, regardless of how many players that is. The command
	 * runs as the console at the world's spawn point. Each timer gets its own offset in
	 * each world, so the same timer in different worlds does not fire on the same tick.
	 */
	private void tickTimers() {
		mTick++;
		if (mTimers.isEmpty()) {
			return;
		}

		for (TimerEntry entry : mTimers) {
			ZoneTimer timer = entry.mTimer;
			PropertyKey property = entry.mKey.property();
			Set<UUID> worldIds = mActiveWorlds.get(property);
			if (worldIds == null || worldIds.isEmpty()) {
				continue;
			}

			Iterator<UUID> iterator = worldIds.iterator();
			while (iterator.hasNext()) {
				UUID worldId = iterator.next();
				int offset = getTimerOffset(worldId, entry.mKey, timer.getPeriod());
				if ((mTick + offset) % timer.getPeriod() != 0) {
					continue;
				}

				World world = Bukkit.getWorld(worldId);
				if (world == null || !hasActivePlayer(world, property)) {
					iterator.remove();
					continue;
				}

				Location spawn = world.getSpawnLocation();
				NmsUtils.getVersionAdapter().runConsoleCommandSilently(
					"execute in " + world.getKey().asString()
						+ " positioned " + spawn.getBlockX() + " " + spawn.getBlockY() + " " + spawn.getBlockZ()
						+ " run " + timer.getCommand()
				);
			}

			if (worldIds.isEmpty()) {
				mActiveWorlds.remove(property);
			}
		}
	}

	private boolean hasActivePlayer(World world, PropertyKey property) {
		for (Player player : world.getPlayers()) {
			if (ZoneManager.getInstance().hasProperty(player.getLocation(), property.namespace(), property.name())) {
				return true;
			}
		}
		return false;
	}

	private int getTimerOffset(UUID worldId, TimerKey timerKey, int period) {
		WorldTimerKey worldTimerKey = new WorldTimerKey(worldId, timerKey);
		Integer existing = mTimerOffsets.get(worldTimerKey);
		if (existing != null) {
			return existing % period;
		}

		int offset = mNextOffsets.getOrDefault(period, 0);
		mNextOffsets.put(period, (offset + 1) % period);
		mTimerOffsets.put(worldTimerKey, offset);
		return offset;
	}

	private void refreshActiveProperties(Player player) {
		ZoneFragment fragment = ZoneManager.getInstance().getZoneFragment(player.getLocation());
		if (fragment == null) {
			return;
		}

		Map<String, Zone> zones = new TreeMap<>(fragment.getParents(player.getWorld()));
		for (Map.Entry<String, Zone> zone : zones.entrySet()) {
			for (String name : zone.getValue().getProperties()) {
				ZoneProperty property = lookup(zone.getKey(), name);
				if (property != null && !property.getTimers().isEmpty()) {
					addActiveWorld(zone.getKey(), name, player.getWorld().getUID());
				}
			}
		}
	}

	private void addActiveWorld(String namespace, String name, UUID worldId) {
		if (namespace == null || namespace.isEmpty() || name == null || name.isEmpty()) {
			return;
		}

		mActiveWorlds.computeIfAbsent(new PropertyKey(namespace, name), key -> new HashSet<>()).add(worldId);
	}

	private @Nullable ZoneProperty lookup(String namespace, String name) {
		if (namespace == null || namespace.isEmpty() || name == null || name.isEmpty()) {
			return null;
		}

		Map<String, ZoneProperty> ns = mZoneProperties.get(namespace);

		return ns == null ? null : ns.get(name);
	}
}
