package com.playmonumenta.scriptedquests.managers;

import com.playmonumenta.common.event.ZonePropertyChangeEvent;
import com.playmonumenta.common.zones.Zone;
import com.playmonumenta.common.zones.ZoneFragment;
import com.playmonumenta.common.zones.ZoneManager;
import com.playmonumenta.scriptedquests.Plugin;
import com.playmonumenta.scriptedquests.quests.QuestDeath;
import com.playmonumenta.scriptedquests.quests.QuestLogin;
import com.playmonumenta.scriptedquests.quests.ZoneProperty;
import com.playmonumenta.scriptedquests.quests.ZonePropertyTimer;
import com.playmonumenta.scriptedquests.utils.NmsUtils;
import com.playmonumenta.scriptedquests.utils.QuestUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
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
	private static final class TimerEntry {
		private final String mNamespace;
		private final String mName;
		private final ZonePropertyTimer mTimer;

		private TimerEntry(String namespace, String name, ZonePropertyTimer timer) {
			mNamespace = namespace;
			mName = name;
			mTimer = timer;
		}
	}

	private final Plugin mPlugin;
	private final Map<String, Map<String, ZoneProperty>> mZoneProperties = new HashMap<>();
	private final Map<String, Map<String, Set<UUID>>> mActivePlayers = new HashMap<>();
	private final List<QuestDeath> mUnscopedDeaths = new ArrayList<>();
	private final List<QuestLogin> mUnscopedLogins = new ArrayList<>();
	private final List<TimerEntry> mTimers = new ArrayList<>();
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

		if (isRemoval) {
			removeActivePlayer(namespaceName, propertyName, player.getUniqueId());
		} else {
			addActivePlayer(namespaceName, propertyName, player.getUniqueId());
		}

		ZoneProperty property = lookup(namespaceName, propertyName);
		if (property == null) {
			return;
		}

		if (isRemoval) {
			property.changeExitEvent(mPlugin, player);
		} else {
			property.changeEnterEvent(mPlugin, player);
		}
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerJoinEvent(PlayerJoinEvent event) {
		refreshActiveProperties(event.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerQuitEvent(PlayerQuitEvent event) {
		UUID uuid = event.getPlayer().getUniqueId();
		for (Map<String, Set<UUID>> namespace : mActivePlayers.values()) {
			for (Set<UUID> players : namespace.values()) {
				players.remove(uuid);
			}
		}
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
		mActivePlayers.clear();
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
		Map<Integer, Integer> nextOffsets = new HashMap<>();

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
				for (ZonePropertyTimer timer : property.getTimers()) {
					int period = timer.getPeriod();
					int offset = nextOffsets.getOrDefault(period, 0);
					timer.setOffset(offset);
					nextOffsets.put(period, (offset + 1) % period);
					mTimers.add(new TimerEntry(namespaceName, propertyName, timer));
				}
			}
		}
	}

	/*
	 * Timers run once per period per world while at least one player in that world is in
	 * a zone with the owning property, regardless of how many players that is. The command
	 * runs as the console at the location of one of those players.
	 */
	private void tickTimers() {
		mTick++;
		if (mTimers.isEmpty()) {
			return;
		}

		for (TimerEntry entry : mTimers) {
			ZonePropertyTimer timer = entry.mTimer;
			if ((mTick + timer.getOffset()) % timer.getPeriod() != 0) {
				continue;
			}

			Map<String, Set<UUID>> namespace = mActivePlayers.get(entry.mNamespace);
			Set<UUID> activePlayers = namespace == null ? null : namespace.get(entry.mName);
			if (activePlayers == null || activePlayers.isEmpty()) {
				continue;
			}

			Map<World, Player> worldPlayers = new HashMap<>();
			for (UUID uuid : activePlayers) {
				Player player = Bukkit.getPlayer(uuid);
				if (player != null && player.isOnline()) {
					worldPlayers.putIfAbsent(player.getWorld(), player);
				}
			}

			for (Player player : worldPlayers.values()) {
				NmsUtils.getVersionAdapter().runConsoleCommandSilently(
					"execute at " + player.getName() + " run " + timer.getCommand()
				);
			}
		}
	}

	private void refreshActiveProperties(Player player) {
		ZoneFragment fragment = ZoneManager.getInstance().getZoneFragment(player.getLocation());
		if (fragment == null) {
			return;
		}

		Map<String, Zone> zones = new TreeMap<>(fragment.getParents(player.getWorld()));
		for (Map.Entry<String, Zone> zone : zones.entrySet()) {
			for (String name : zone.getValue().getProperties()) {
				addActivePlayer(zone.getKey(), name, player.getUniqueId());
			}
		}
	}

	private void addActivePlayer(String namespace, String name, UUID uuid) {
		if (namespace == null || namespace.isEmpty() || name == null || name.isEmpty()) {
			return;
		}

		mActivePlayers.computeIfAbsent(namespace, key -> new HashMap<>())
			.computeIfAbsent(name, key -> new HashSet<>())
			.add(uuid);
	}

	private void removeActivePlayer(String namespace, String name, UUID uuid) {
		if (namespace == null || name == null) {
			return;
		}

		Map<String, Set<UUID>> namespacePlayers = mActivePlayers.get(namespace);
		if (namespacePlayers == null) {
			return;
		}

		Set<UUID> players = namespacePlayers.get(name);
		if (players != null) {
			players.remove(uuid);
			if (players.isEmpty()) {
				namespacePlayers.remove(name);
			}
		}

		if (namespacePlayers.isEmpty()) {
			mActivePlayers.remove(namespace);
		}
	}

	private @Nullable ZoneProperty lookup(String namespace, String name) {
		if (namespace == null || namespace.isEmpty() || name == null || name.isEmpty()) {
			return null;
		}

		Map<String, ZoneProperty> ns = mZoneProperties.get(namespace);

		return ns == null ? null : ns.get(name);
	}
}
