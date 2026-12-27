package com.supplydrop;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;

final class Loot {
   /** There is no mace in the drop, so its enchantments would only be dead books. */
   private static final Set<String> MACE_ONLY = Set.of("minecraft:density", "minecraft:breach", "minecraft:wind_burst");

   private Loot() {
   }

   /** Everything for one drop, already without the items that must never drop. */
   static List<ItemStack> fill(DropConfig config, DropConfig.Theme theme, ServerLevel level, BlockPos pos) {
      // The mod's own loot goes first, so it can't be the part that doesn't fit.
      List<ItemStack> out = roll(theme.loot, level.registryAccess(), level.getRandom());
      Identifier id = theme.lootTable == null ? null : Identifier.tryParse(theme.lootTable);
      if (id != null) {
         LootTable table = level.getServer().reloadableRegistries().getLootTable(ResourceKey.create(Registries.LOOT_TABLE, id));
         if (table == LootTable.EMPTY) SupplyDrop.LOGGER.warn("Unknown loot table '{}' in config/supplydrop.json", theme.lootTable);
         LootParams params = new LootParams.Builder(level).withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos)).create(LootContextParamSets.CHEST);
         for (int i = 0; i < theme.chests; i++) table.getRandomItems(params, stack -> merge(out, stack));
      }
      out.removeIf(stack -> banned(stack, config.neverDrop, theme.allow));
      return out;
   }

   /** Tops up matching stacks, so several chests' worth of loot fits in one barrel. */
   private static void merge(List<ItemStack> out, ItemStack stack) {
      for (ItemStack other : out) {
         if (stack.isEmpty()) return;
         if (!ItemStack.isSameItemSameComponents(other, stack)) continue;
         int move = Math.min(stack.getCount(), other.getMaxStackSize() - other.getCount());
         if (move > 0) {
            other.grow(move);
            stack.shrink(move);
         }
      }
      if (!stack.isEmpty()) out.add(stack);
   }

   private static boolean banned(ItemStack stack, List<String> neverDrop, List<String> allow) {
      String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
      if (neverDrop.contains(id) && !allow.contains(id)) return true;
      return stack.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).keySet().stream()
         .anyMatch(h -> h.unwrapKey().map(k -> MACE_ONLY.contains(k.identifier().toString())).orElse(false));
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
