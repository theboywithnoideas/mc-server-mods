package com.supplydrop;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
   public List<Pool> loot = defaultLoot();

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
      if (loot == null) loot = defaultLoot();
      minPlayers = Math.max(1, minPlayers);
      intervalMinutes = Math.max(0.05, intervalMinutes);
      fallSeconds = Math.max(1, fallSeconds);
      despawnMinutes = Math.max(0.05, despawnMinutes);
      maxDistance = Math.max(16, maxDistance);
      minDistance = Math.clamp(minDistance, 0, maxDistance / 2);
      return this;
   }

   private static List<Pool> defaultLoot() {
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
