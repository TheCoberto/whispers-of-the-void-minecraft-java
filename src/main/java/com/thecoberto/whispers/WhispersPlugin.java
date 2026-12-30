package com.thecoberto.whispers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Whispers of the Void for Paper: a port of the Bedrock add-on. Creatures that
 * stalk, hide and watch you (the Shifter, its presence, Herobrine, Eyes in the
 * Dark, staring animals) and two bosses (Mutant Creeper, Skeleton King).
 *
 * Creatures spawn every so often near each player in the Overworld, with a
 * chance, a distance band and (for some) darkness.
 */
public final class WhispersPlugin extends JavaPlugin {
	static NamespacedKey KIND;

	/** A creature that spawns on its own. */
	private record Rule(String setting, String kind, int everyTicks, double chance, int minDistance, int maxDistance, int maxLight) {
	}

	private static final List<Rule> RULES = List.of(
			new Rule("shifter", "disguise", 3000, 0.06, 24, 48, 15),
			new Rule("shifter", "shifter", 6000, 0.015, 30, 48, 15),
			new Rule("presence", "presence", 4800, 0.02, 16, 32, 7),
			new Rule("herobrine", "herobrine", 6000, 0.05, 28, 48, 15),
			new Rule("eyes", "eyes", 3000, 0.10, 18, 40, 4));

	static final List<String> SETTINGS = List.of("shifter", "presence", "herobrine", "eyes", "staring", "bosses");
	static final List<String> SUMMONABLE = List.of("shifter", "disguise", "shifted_player", "presence", "herobrine",
			"eyes", "mutant_creeper", "skeleton_king");

	Shifter shifter;
	Presence presence;
	Eyes eyes;
	StaringAnimals staring;
	Bosses bosses;
	/** Herobrine and Shifted Players, or null without Citizens. */
	Npcs npcs;

	/** Extra spawning asked for by another plugin; lasts until clearBoosts or a restart. */
	private record Boost(double multiplier, int limit, Predicate<Player> who) {
	}

	private static final int BOOST_EVERY = 200;
	private final Map<String, Boost> boosts = new HashMap<>();
	private int boostedBosses;

	private long tick;

	@Override
	public void onEnable() {
		saveDefaultConfig();
		KIND = new NamespacedKey(this, "kind");
		shifter = new Shifter(this);
		presence = new Presence(this);
		eyes = new Eyes(this);
		staring = new StaringAnimals(this);
		bosses = new Bosses(this);
		if (Bukkit.getPluginManager().isPluginEnabled("Citizens")) {
			npcs = new Npcs(this);
		} else {
			getLogger().info("Citizens isn't installed: Herobrine and Shifted Players are off.");
		}
		for (Object listener : new Object[] {shifter, presence, eyes, staring, bosses}) {
			getServer().getPluginManager().registerEvents((org.bukkit.event.Listener) listener, this);
		}
		if (npcs != null) getServer().getPluginManager().registerEvents(npcs, this);
		Bukkit.getScheduler().runTaskTimer(this, this::spawnTick, 20, 20);
	}

	@Override
	public void onDisable() {
		shifter.removeAll();
		eyes.removeAll();
		if (npcs != null) npcs.removeAll();
	}

	// ---------- Settings ----------

	boolean enabled(String setting) {
		return getConfig().getBoolean("spawns." + setting, true);
	}

	/** Worlds meant to be safe (minigames, lounges): creatures there only watch from afar. */
	boolean isWatchOnly(World world) {
		return getConfig().getStringList("watch-only-worlds").stream().anyMatch(name -> name.equalsIgnoreCase(world.getName()));
	}

	// ---------- Boosts (Coberto's Utilities' Face Moon calls these by reflection) ----------

	/**
	 * Makes a creature spawn about multiplier times as often around the players who pass the test.
	 * creature is "eyes", "herobrine" or "bosses". limit is how many can be near a player at once,
	 * or for bosses, how many extra ones can come in all. Creatures turned off stay off.
	 */
	public void boost(String creature, double multiplier, int limit, Predicate<Player> who) {
		boosts.put(creature, new Boost(multiplier, limit, who));
		if (creature.equals("bosses")) boostedBosses = 0;
	}

	public void clearBoosts() {
		boosts.clear();
	}

	/** Whether this natural spawn becomes an extra boss. Counts it if so. */
	boolean rollBoostedBoss(Location at, double baseChance) {
		Boost boost = boosts.get("bosses");
		if (boost == null || boostedBosses >= boost.limit()) return false;
		if (ThreadLocalRandom.current().nextDouble() >= baseChance * boost.multiplier()) return false;
		Player near = nearestPlayer(at, 128);
		return near != null && boost.who().test(near);
	}

	void countBoostedBoss() {
		boostedBosses++;
	}

	/** On top of the normal rolls, in small steps so a boost is felt within one night. */
	private void boostTick() {
		for (Rule rule : RULES) {
			Boost boost = boosts.get(rule.kind());
			if (boost == null || !enabled(rule.setting())) continue;
			double chance = rule.chance() * boost.multiplier() * BOOST_EVERY / rule.everyTicks();
			for (Player player : Bukkit.getOnlinePlayers()) {
				if (player.getWorld().getEnvironment() != World.Environment.NORMAL || !isPlaying(player)
						|| isWatchOnly(player.getWorld()) || !boost.who().test(player)) continue;
				if (ThreadLocalRandom.current().nextDouble() >= chance) continue;
				if (countNearby(player.getLocation(), rule.kind(), 64) >= boost.limit()) continue;
				Location spot = findSpot(player.getLocation(), rule.minDistance(), rule.maxDistance(), rule.maxLight());
				if (spot != null) spawn(rule.kind(), spot, player);
			}
		}
	}

	// ---------- Natural spawning ----------

	private void spawnTick() {
		tick += 20;
		if (!boosts.isEmpty() && tick % BOOST_EVERY == 0) boostTick();
		for (Rule rule : RULES) {
			if (tick % rule.everyTicks() != 0 || !enabled(rule.setting())) continue;
			for (Player player : Bukkit.getOnlinePlayers()) {
				if (player.getWorld().getEnvironment() != World.Environment.NORMAL || !isPlaying(player)) continue;
				boolean watchOnly = isWatchOnly(player.getWorld());
				// Safe worlds (minigames, lounges): only watchers, never anything that attacks or blinds.
				if (watchOnly && (rule.kind().equals("disguise") || rule.kind().equals("presence"))) continue;
				double chance = watchOnly ? rule.chance() * getConfig().getDouble("watch-only-chance", 0.5) : rule.chance();
				if (ThreadLocalRandom.current().nextDouble() >= chance) continue;
				// Like the Bedrock density limit: one of each near a player at a time.
				if (nearby(player.getLocation(), rule.kind(), 64)) continue;
				Location spot = findSpot(player.getLocation(), rule.minDistance(), rule.maxDistance(), rule.maxLight());
				if (spot == null) continue;
				if (rule.kind().equals("shifter") && watchOnly) {
					// Safe worlds: a harmless watcher, far off, that fades away.
					spot.setDirection(player.getLocation().toVector().subtract(spot.toVector()));
					shifter.spawnWatcher(spot);
				} else if (rule.kind().equals("shifter")) {
					// Natural Shifters face the player and may just stand there watching.
					spot.setDirection(player.getLocation().toVector().subtract(spot.toVector()));
					shifter.spawnNatural(spot);
				} else spawn(rule.kind(), spot, player);
			}
		}
	}

	/** Spawns a creature. Returns false if it can't (like Herobrine without Citizens). */
	boolean spawn(String kind, Location at, Player near) {
		switch (kind) {
			case "disguise" -> shifter.spawnDisguise(at);
			case "shifter" -> shifter.spawnShifter(at);
			case "presence" -> presence.start(near);
			case "eyes" -> eyes.spawn(at);
			case "mutant_creeper" -> bosses.spawnMutantCreeper(at);
			case "skeleton_king" -> bosses.spawnSkeletonKing(at);
			case "herobrine" -> {
				if (npcs == null) return false;
				npcs.spawnHerobrine(at);
			}
			case "shifted_player" -> {
				if (npcs == null) return false;
				npcs.spawnShiftedPlayer(at);
			}
			default -> {
				return false;
			}
		}
		return true;
	}

	/**
	 * A random standing spot min-max blocks from a player, at their level (for caves) or
	 * on the surface, no brighter than maxLight. Null if none was found.
	 */
	static Location findSpot(Location center, int min, int max, int maxLight) {
		World world = center.getWorld();
		ThreadLocalRandom random = ThreadLocalRandom.current();
		for (int attempt = 0; attempt < 12; attempt++) {
			double angle = random.nextDouble(Math.PI * 2);
			double distance = random.nextDouble(min, max + 1);
			int x = (int) Math.floor(center.getX() + Math.cos(angle) * distance);
			int z = (int) Math.floor(center.getZ() + Math.sin(angle) * distance);
			if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
			// First near the player's height (caves), then the surface.
			Block feet = null;
			for (int dy = 8; dy >= -8 && feet == null; dy--) {
				Block b = world.getBlockAt(x, center.getBlockY() + dy, z);
				if (standable(b)) feet = b;
			}
			if (feet == null) {
				Block top = world.getHighestBlockAt(x, z).getRelative(0, 1, 0);
				if (standable(top)) feet = top;
			}
			if (feet == null || feet.getLightLevel() > maxLight) continue;
			return feet.getLocation().add(0.5, 0, 0.5);
		}
		return null;
	}

	private static boolean standable(Block feet) {
		return feet.isPassable() && !feet.isLiquid() && feet.getRelative(0, 1, 0).isPassable()
				&& feet.getRelative(0, -1, 0).getType().isSolid() && feet.getRelative(0, -1, 0).getType() != Material.BEDROCK;
	}

	// ---------- Shared helpers ----------

	static void tag(Entity entity, String kind) {
		entity.getPersistentDataContainer().set(KIND, PersistentDataType.STRING, kind);
	}

	static String kindOf(Entity entity) {
		return entity == null ? null : entity.getPersistentDataContainer().get(KIND, PersistentDataType.STRING);
	}

	static boolean nearby(Location at, String kind, double radius) {
		return countNearby(at, kind, radius) > 0;
	}

	static int countNearby(Location at, String kind, double radius) {
		return at.getWorld().getNearbyEntities(at, radius, radius, radius, e -> kind.equals(kindOf(e))).size();
	}

	/** Survival or adventure: creative and spectator players are left alone. */
	static boolean isPlaying(Player player) {
		// Citizens NPCs (Herobrine, Shifted Players, the Shifter's body) are Players too: never count them,
		// or each one finds itself as the nearest player, 0 blocks away.
		if (player.hasMetadata("NPC")) return false;
		return player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE;
	}

	static Player nearestPlayer(Location at, double radius) {
		Player best = null;
		double bestDistance = radius * radius;
		for (Player p : at.getWorld().getPlayers()) {
			if (!isPlaying(p)) continue;
			double d = p.getLocation().distanceSquared(at);
			if (d <= bestDistance) {
				best = p;
				bestDistance = d;
			}
		}
		return best;
	}

	private static final java.util.Set<Material> TORCHES = java.util.EnumSet.of(Material.TORCH, Material.WALL_TORCH,
			Material.SOUL_TORCH, Material.SOUL_WALL_TORCH);

	/** Puts out up to max torches within radius, with a puff of smoke. */
	static void snuffTorches(Location at, int radius, int max) {
		int snuffed = 0;
		for (int dx = -radius; dx <= radius && snuffed < max; dx++) {
			for (int dy = -1; dy <= 2 && snuffed < max; dy++) {
				for (int dz = -radius; dz <= radius && snuffed < max; dz++) {
					Block b = at.getBlock().getRelative(dx, dy, dz);
					if (!TORCHES.contains(b.getType())) continue;
					b.setType(Material.AIR);
					Location c = b.getLocation().add(0.5, 0.7, 0.5);
					at.getWorld().spawnParticle(Particle.SMOKE, c, 4, 0.05, 0.05, 0.05, 0.01);
					at.getWorld().playSound(c, Sound.BLOCK_FIRE_EXTINGUISH, 0.3f, 1.4f);
					snuffed++;
				}
			}
		}
	}

	static void smoke(Location at) {
		at.getWorld().spawnParticle(Particle.LARGE_SMOKE, at.clone().add(0, 1, 0), 12, 0.3, 0.8, 0.3, 0.01);
	}

	// ---------- Commands ----------

	@Override
	public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
		if (args.length >= 1 && args[0].equalsIgnoreCase("spawns")) {
			if (args.length == 3 && SETTINGS.contains(args[1].toLowerCase(Locale.ROOT))
					&& (args[2].equalsIgnoreCase("on") || args[2].equalsIgnoreCase("off"))) {
				String setting = args[1].toLowerCase(Locale.ROOT);
				boolean on = args[2].equalsIgnoreCase("on");
				getConfig().set("spawns." + setting, on);
				saveConfig();
				Bukkit.broadcast(Component.text("Whispers of the Void: ", NamedTextColor.DARK_PURPLE)
						.append(Component.text(sender.getName() + " turned " + setting + " spawning " + (on ? "on" : "off") + ".", NamedTextColor.WHITE)));
				return true;
			}
			Component list = Component.text("Spawning (change with /whispers spawns <creature> on|off):", NamedTextColor.DARK_PURPLE);
			for (String s : SETTINGS) {
				list = list.append(Component.newline()).append(Component.text(s + ": ", NamedTextColor.WHITE))
						.append(enabled(s) ? Component.text("on", NamedTextColor.GREEN) : Component.text("off", NamedTextColor.RED));
			}
			sender.sendMessage(list);
			return true;
		}
		if ((args.length == 2 || args.length == 3) && args[0].equalsIgnoreCase("summon")) {
			if (!(sender instanceof Player player)) return error(sender, "Only players can summon (it appears in front of you).");
			String kind = args[1].toLowerCase(Locale.ROOT);
			if (!SUMMONABLE.contains(kind)) return error(sender, "Creatures: " + String.join(", ", SUMMONABLE));
			// Far enough by default that Herobrine doesn't vanish and a Shifted Player doesn't reveal at once.
			int distance = switch (kind) {
				case "herobrine" -> 24;
				case "shifter", "shifted_player" -> 16;
				default -> 4;
			};
			if (args.length == 3) {
				try {
					distance = Integer.parseInt(args[2]);
				} catch (NumberFormatException e) {
					return error(sender, "Distance must be a whole number of blocks.");
				}
				if (distance < 1 || distance > 64) return error(sender, "Distance must be 1-64 blocks.");
			}
			Location at = player.getLocation().add(player.getLocation().getDirection().setY(0).normalize().multiply(distance));
			at.setY(player.getLocation().getY());
			at = standingSpot(at);
			at.setDirection(player.getLocation().toVector().subtract(at.toVector()));
			if (!spawn(kind, at, player)) return error(sender, "That needs the Citizens plugin.");
			sender.sendMessage(Component.text("Summoned " + kind + "."));
			return true;
		}
		if (args.length == 1 && args[0].equalsIgnoreCase("stare")) {
			if (!(sender instanceof Player player)) return error(sender, "Only players can do that.");
			if (!staring.stare(player)) return error(sender, "No cows, pigs, sheep or chickens within 24 blocks.");
			return true;
		}
		return false;
	}

	@Override
	public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
		List<String> options = new ArrayList<>();
		if (args.length == 1) options.addAll(List.of("spawns", "summon", "stare"));
		else if (args.length == 2 && args[0].equalsIgnoreCase("spawns")) options.addAll(SETTINGS);
		else if (args.length == 2 && args[0].equalsIgnoreCase("summon")) options.addAll(SUMMONABLE);
		else if (args.length == 3 && args[0].equalsIgnoreCase("spawns")) options.addAll(List.of("on", "off"));
		else if (args.length == 3 && args[0].equalsIgnoreCase("summon")) options.addAll(List.of("16", "24", "32", "48"));
		String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
		return options.stream().filter(o -> o.startsWith(typed)).toList();
	}

	/** The nearest spot to stand on (solid below, two free blocks), searching up and down from at. */
	private static Location standingSpot(Location at) {
		World world = at.getWorld();
		int x = at.getBlockX(), z = at.getBlockZ(), y0 = at.getBlockY();
		for (int i = 0; i <= 24; i++) {
			for (int y : new int[] {y0 - i, y0 + i}) {
				if (world.getBlockAt(x, y - 1, z).getType().isSolid() && world.getBlockAt(x, y, z).isPassable()
						&& world.getBlockAt(x, y + 1, z).isPassable()) {
					return new Location(world, x + 0.5, y, z + 0.5);
				}
			}
		}
		return at;
	}

	private static boolean error(CommandSender sender, String message) {
		sender.sendMessage(Component.text(message, NamedTextColor.RED));
		return true;
	}
}
