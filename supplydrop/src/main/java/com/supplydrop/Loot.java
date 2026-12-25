package com.supplydrop;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;

final class Loot {
   /** There is no mace in the drop, so its enchantments would only be dead books. */
   private static final Set<String> MACE_ONLY = Set.of("minecraft:density", "minecraft:breach", "minecraft:wind_burst");

   private Loot() {
   }

   static List<ItemStack> roll(List<DropConfig.Pool> pools, RegistryAccess registries, RandomSource random) {
      List<ItemStack> out = new ArrayList<>();
      for (DropConfig.Pool pool : pools) {
         if (pool == null || pool.entries == null) continue;
         List<DropConfig.Entry> left = new ArrayList<>(pool.entries);
         left.removeIf(e -> e == null || e.weight <= 0);
         int rolls = between(random, pool.minRolls, pool.maxRolls);
         for (int i = 0; i < rolls && !left.isEmpty(); i++) {
            DropConfig.Entry e = pick(left, random);
            left.remove(e);
            add(out, e, registries, random);
         }
      }
      return out;
   }

   private static DropConfig.Entry pick(List<DropConfig.Entry> entries, RandomSource random) {
      int roll = random.nextInt(entries.stream().mapToInt(e -> e.weight).sum());
      for (DropConfig.Entry e : entries) {
         roll -= e.weight;
         if (roll < 0) return e;
      }
      return entries.getLast();
   }

   private static void add(List<ItemStack> out, DropConfig.Entry e, RegistryAccess registries, RandomSource random) {
      Identifier id = e.item == null ? null : Identifier.tryParse(e.item);
      Optional<Item> item = id == null ? Optional.empty() : BuiltInRegistries.ITEM.getOptional(id);
      if (item.isEmpty()) {
         SupplyDrop.LOGGER.warn("Unknown loot item '{}' in config/supplydrop.json", e.item);
         return;
      }
      int count = between(random, e.min, e.max);
      while (count > 0) {
         ItemStack stack = new ItemStack(item.get());
         int size = Math.min(count, stack.getMaxStackSize());
         stack.setCount(size);
         count -= size;
         if (e.potion != null) {
            Identifier potionId = Identifier.tryParse(e.potion);
            Optional<Holder.Reference<Potion>> potion = potionId == null ? Optional.empty() : BuiltInRegistries.POTION.get(potionId);
            if (potion.isEmpty()) {
               SupplyDrop.LOGGER.warn("Unknown potion '{}' in config/supplydrop.json", e.potion);
               return;
            }
            stack.set(DataComponents.POTION_CONTENTS, new PotionContents(potion.get()));
         }
         if (e.enchantLevel > 0) {
            stack = EnchantmentHelper.enchantItem(random, stack, e.enchantLevel,
               registries.lookupOrThrow(Registries.ENCHANTMENT).listElements().filter(Loot::allowed).map(h -> (Holder<Enchantment>)h));
         }
         if (!stack.isEmpty()) out.add(stack);
      }
   }

   private static boolean allowed(Holder.Reference<Enchantment> h) {
      return h.is(EnchantmentTags.ON_RANDOM_LOOT) && !h.is(EnchantmentTags.CURSE) && !MACE_ONLY.contains(h.key().identifier().toString());
   }

   private static int between(RandomSource random, int min, int max) {
      return max <= min ? min : min + random.nextInt(max - min + 1);
   }
}
