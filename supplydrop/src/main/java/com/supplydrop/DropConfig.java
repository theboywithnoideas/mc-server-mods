package com.supplydrop;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** config/supplydrop.json */
public final class DropConfig {
   private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

   /** Only players in these worlds count, and drops only land there. */
   public List<String> worlds = new ArrayList<>(List.of("serverworlds:survival_new"));
   public int minPlayers = 2;
   public double intervalMinutes = 15;
   /** Time from the announcement until the barrel lands. */
   public double fallSeconds = 60;
   /** Time from landing until the barrel and whatever is left in it disappear. */
   public double despawnMinutes = 10;
   public int minDistance = 200;
   public int maxDistance = 1000;
   /** How close players must stay to an ultra-rare drop for its timer to run. */
   public int guardRadius = 24;
   /** Items that are taken out of every drop, whatever loot table they came from. */
   public List<String> neverDrop = new ArrayList<>(List.of("minecraft:elytra", "minecraft:mace", "minecraft:heavy_core"));
   /** One of these is picked for each drop; a higher weight comes up more often. */
   public List<Theme> themes = defaultThemes();

   public static final class Theme {
      public String name = "Supply Drop";
      public int weight = 1;
      /** Chat colour name such as "gold" or "dark_aqua", or a hex code such as "#ff8800". */
      public String color = "gold";
      public String announcement = "Supply drop incoming!";
      /** A loot table from the game or a datapack, filled in like a structure chest. Optional. */
      public String lootTable;
      /** How many chests' worth of that loot table go in. */
      public int chests = 1;
      /** The mod's own loot, on its own or on top of the loot table. */
      public List<Pool> loot = new ArrayList<>();

      /** Above 0 makes it an ultra-rare drop: the barrel stays locked until players have stood by it for this long. */
      public double guardMinutes;
      /** Items from neverDrop that this drop may have anyway. */
      public List<String> allow = new ArrayList<>();

      boolean ultraRare() {
         return guardMinutes > 0;
      }

      boolean special() {
         return lootTable != null;
      }
   }

   /** Picks between minRolls and maxRolls different entries. */
   public static final class Pool {
      public String name = "";
      public int minRolls = 1;
      public int maxRolls = 1;
      public List<Entry> entries = new ArrayList<>();
   }

   public static final class Entry {
      public String item;
      public int min = 1;
      public int max = 1;
      public int weight = 1;
      /** Enchanting-table level; 0 leaves the item plain. "minecraft:book" becomes an enchanted book. */
      public int enchantLevel;
      /** For potions, e.g. "minecraft:strong_healing". */
      public String potion;
   }

   static DropConfig load(Path file) {
      if (!Files.exists(file)) {
         DropConfig fresh = new DropConfig();
         try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(fresh));
         } catch (Exception e) {
            SupplyDrop.LOGGER.error("Could not write {}", file, e);
         }
         return fresh;
      }
      try {
         DropConfig c = GSON.fromJson(Files.readString(file), DropConfig.class);
         return c == null ? new DropConfig() : c.clean();
      } catch (Exception e) {
         SupplyDrop.LOGGER.error("Could not read {}, using the defaults", file, e);
         return new DropConfig();
      }
   }

   DropConfig clean() {
      if (worlds == null) worlds = new ArrayList<>();
      if (neverDrop == null) neverDrop = new ArrayList<>();
      if (themes == null) themes = new ArrayList<>();
      themes.removeIf(t -> t == null || t.name == null || t.name.isBlank());
      if (themes.isEmpty()) themes = defaultThemes();
      for (Theme t : themes) {
         if (t.announcement == null) t.announcement = t.name + " incoming!";
         if (t.allow == null) t.allow = new ArrayList<>();
         if (t.loot == null) t.loot = new ArrayList<>();
         t.chests = Math.clamp(t.chests, 1, 10);
      }
      guardRadius = Math.max(3, guardRadius);
      minPlayers = Math.max(1, minPlayers);
      intervalMinutes = Math.max(0.05, intervalMinutes);
      fallSeconds = Math.max(1, fallSeconds);
      despawnMinutes = Math.max(0.05, despawnMinutes);
      maxDistance = Math.max(16, maxDistance);
      minDistance = Math.clamp(minDistance, 0, maxDistance / 2);
      return this;
   }

   Theme pickTheme(Random random) {
      return pick(themes, random);
   }

   static Theme pick(List<Theme> themes, Random random) {
      int total = themes.stream().mapToInt(t -> Math.max(0, t.weight)).sum();
      if (total <= 0) return themes.getFirst();
      int roll = random.nextInt(total);
      for (Theme t : themes) {
         roll -= Math.max(0, t.weight);
         if (roll < 0) return t;
      }
      return themes.getLast();
   }

   private static List<Theme> defaultThemes() {
      List<Theme> all = new ArrayList<>();
      Theme normal = new Theme();
      normal.weight = 21;
      normal.loot = normalLoot();
      all.add(normal);
      all.add(theme("End Ship", 6, "light_purple", "An End ship is crashing down!", "end_city_treasure", 3));
      all.add(theme("Ancient City", 6, "dark_aqua", "Something from an ancient city is rising to the surface!", "ancient_city", 2));
      all.add(theme("Trial Chamber", 6, "blue", "A trial chamber vault has burst open!", "trial_chambers/reward_ominous", 3));
      all.add(theme("Woodland Mansion", 3, "dark_green", "The illagers dropped their mansion loot!", "woodland_mansion", 3));
      all.add(theme("Desert Temple", 3, "yellow", "A desert temple has been raided!", "desert_pyramid", 4));
      all.add(theme("Buried Treasure", 3, "aqua", "A pirate's buried treasure has been dug up!", "buried_treasure", 3));
      all.add(theme("Stronghold", 3, "gray", "A stronghold has been broken into!", "stronghold_corridor", 4));
      all.add(theme("Jungle Temple", 3, "green", "A jungle temple's treasure has been found!", "jungle_temple", 4));
      all.add(theme("Pillager Outpost", 3, "dark_red", "The pillagers are losing their stash!", "pillager_outpost", 4));
      // Together about 1 drop in 20.
      all.add(ultra(theme("Bastion Treasure", 1, "gold", "The piglins lost their bastion treasure!", "bastion_treasure", 2)));
      all.add(ultra(theme("Nether Fortress", 1, "red", "A Nether fortress vault fell through a portal!", "nether_bridge", 3)));
      Theme core = ultra(theme("Heavy Core", 1, "dark_purple", "A heavy core has been ripped out of a trial chamber!", "trial_chambers/reward_ominous", 3));
      core.loot.add(pool("heavy core", 1, 1, item("heavy_core", 1, 1, 1)));
      core.allow.add("minecraft:heavy_core");
      all.add(core);
      return all;
   }

   private static Theme theme(String name, int weight, String color, String announcement, String chest, int chests) {
      Theme t = new Theme();
      t.name = name;
      t.weight = weight;
      t.color = color;
      t.announcement = announcement;
      t.lootTable = "minecraft:chests/" + chest;
      t.chests = chests;
      // Structure chests can roll badly, so every drop is still worth the trip.
      t.loot.add(pool("always", 2, 2, item("diamond", 2, 5, 1), item("golden_apple", 1, 3, 1)));
      return t;
   }

   private static Theme ultra(Theme t) {
      t.guardMinutes = 10;
      t.loot.add(pool("ultra rare", 2, 2, item("netherite_ingot", 1, 3, 1), item("enchanted_golden_apple", 1, 1, 1)));
      return t;
   }

   private static List<Pool> normalLoot() {
      List<Pool> pools = new ArrayList<>();
      pools.add(pool("valuables", 4, 4,
         item("emerald", 8, 20, 1), item("diamond", 3, 8, 1), item("gold_ingot", 8, 24, 1), item("golden_apple", 2, 5, 1)));
      pools.add(pool("potions", 2, 4,
         potion("splash_potion", "strong_healing", 2, 4, 4), potion("potion", "strong_swiftness", 1, 2, 3),
         potion("potion", "strong_strength", 1, 2, 3), potion("potion", "long_fire_resistance", 1, 2, 3),
         potion("splash_potion", "strong_regeneration", 1, 2, 2), potion("potion", "long_invisibility", 1, 1, 1)));
      Pool armour = pool("armour", 2, 3);
      for (String piece : List.of("helmet", "chestplate", "leggings", "boots")) {
         armour.entries.add(gear("iron_" + piece, 20, 3));
         armour.entries.add(gear("diamond_" + piece, 22, 2));
      }
      pools.add(armour);
      pools.add(pool("books", 1, 2, gear("book", 20, 3), gear("book", 30, 2)));
      pools.add(pool("extras", 2, 3,
         item("ender_pearl", 2, 6, 5), item("experience_bottle", 8, 20, 5), item("arrow", 16, 32, 4),
         gear("diamond_sword", 20, 2), gear("bow", 20, 2), gear("iron_spear", 20, 2), gear("diamond_spear", 20, 1),
         item("enchanted_golden_apple", 1, 1, 1)));
      return pools;
   }

   private static Pool pool(String name, int min, int max, Entry... entries) {
      Pool p = new Pool();
      p.name = name;
      p.minRolls = min;
      p.maxRolls = max;
      p.entries.addAll(List.of(entries));
      return p;
   }

   private static Entry item(String id, int min, int max, int weight) {
      Entry e = new Entry();
      e.item = "minecraft:" + id;
      e.min = min;
      e.max = max;
      e.weight = weight;
      return e;
   }

   private static Entry gear(String id, int level, int weight) {
      Entry e = item(id, 1, 1, weight);
      e.enchantLevel = level;
      return e;
   }

   private static Entry potion(String id, String potion, int min, int max, int weight) {
      Entry e = item(id, min, max, weight);
      e.potion = "minecraft:" + potion;
      return e;
   }
}
