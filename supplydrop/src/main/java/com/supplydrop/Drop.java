package com.supplydrop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.BossEvent;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** One supply drop: looks for a landing spot, falls, sits there to be looted, then disappears. */
final class Drop {
   static final String NAME = "Supply Drop";
   private static final int FALL_HEIGHT = 60;
   private static final int CHUNK_TIMEOUT_TICKS = 20 * 30;
   private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

   enum Phase { SEARCHING, FALLING, LANDED, DONE }

   final ServerLevel level;
   private final DropConfig config;
   private final List<DropSpot.Point> candidates;
   private final Map<UUID, ServerBossEvent> bars = new HashMap<>();
   Phase phase = Phase.SEARCHING;
   private int tries;
   private int ticks;
   private ChunkPos ticketed;
   private BlockPos backup;
   BlockPos landing;
   /** Where the barrel is right now, and what it replaced there. */
   private BlockPos barrel;
   private BlockState replaced;
   private int topY;
   private ArmorStand label;
   private String firstOpener;

   Drop(ServerLevel level, DropConfig config, List<DropSpot.Point> candidates) {
      this.level = level;
      this.config = config;
      this.candidates = candidates;
   }

   int topY() {
      return topY;
   }

   boolean isBarrel(ServerLevel l, BlockPos pos) {
      return l == level && pos.equals(barrel);
   }

   void tick() {
      switch (phase) {
         case SEARCHING -> search();
         case FALLING -> fall();
         case LANDED -> sit();
         case DONE -> {
         }
      }
   }

   // ------------------------------------------------------------------ finding a spot

   /** Loads candidate chunks in the background, one at a time, until one has dry open ground. */
   private void search() {
      if (tries >= candidates.size()) {
         if (backup == null) {
            SupplyDrop.LOGGER.warn("No place for a supply drop in {}", level.dimension().identifier());
            release();
            phase = Phase.DONE;
            return;
         }
         // Only water or treetops nearby: land there rather than skipping the drop.
         hold(ChunkPos.containing(backup));
         if (level.getChunkSource().getChunkNow(ticketed.x(), ticketed.z()) == null) {
            if (++ticks > CHUNK_TIMEOUT_TICKS) backup = null;
            return;
         }
         start(backup);
         return;
      }
      DropSpot.Point p = candidates.get(tries);
      BlockPos column = BlockPos.containing(p.x(), 0, p.z());
      if (!level.getWorldBorder().isWithinBounds(column)) {
         next();
         return;
      }
      hold(ChunkPos.containing(column));
      if (level.getChunkSource().getChunkNow(ticketed.x(), ticketed.z()) == null) {
         if (++ticks > CHUNK_TIMEOUT_TICKS) next();
         return;
      }
      BlockPos ground = ground(column);
      if (ground == null) {
         next();
         return;
      }
      BlockState below = level.getBlockState(ground.below());
      if (!below.getFluidState().isEmpty() || below.is(BlockTags.LEAVES)) {
         if (backup == null && !below.is(Blocks.LAVA)) backup = ground;
         next();
         return;
      }
      start(ground);
   }

   private void next() {
      tries++;
      ticks = 0;
   }

   /** First open block above the ground, or null when there is none. Never a block somebody built. */
   private BlockPos ground(BlockPos column) {
      int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, column.getX(), column.getZ());
      BlockPos pos = column.atY(y);
      if (y <= level.getMinY() || y >= level.getMaxY()) return null;
      BlockState state = level.getBlockState(pos);
      return state.isAir() || state.canBeReplaced() && state.getFluidState().isEmpty() ? pos : null;
   }

   private void hold(ChunkPos pos) {
      if (pos.equals(ticketed)) return;
      release();
      ticketed = pos;
      level.getChunkSource().addTicketWithRadius(TICKET, pos, 1);
   }

   private void release() {
      if (ticketed != null) level.getChunkSource().removeTicketWithRadius(TICKET, ticketed, 1);
      ticketed = null;
   }

   // ------------------------------------------------------------------ falling

   private void start(BlockPos pos) {
      landing = pos;
      topY = Math.min(pos.getY() + FALL_HEIGHT, level.getMaxY());
      phase = Phase.FALLING;
      ticks = 0;
      SupplyDrop.saveState();
      SupplyDrop.LOGGER.info("Supply drop heading for {} in {}", pos.toShortString(), level.dimension().identifier());
      for (ServerPlayer p : level.players()) {
         p.sendSystemMessage(Component.literal("Supply drop incoming! ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
            .append(plain("It lands in " + DropSpot.clock(fallTicks()) + " at ", ChatFormatting.YELLOW))
            .append(plain(coords(), ChatFormatting.WHITE))
            .append(plain(", " + distance(p) + " blocks " + direction(p) + " of you.", ChatFormatting.YELLOW)));
         sound(p, SoundEvents.PLAYER_LEVELUP, 0.7f);
      }
   }

   private int fallTicks() {
      return (int)(config.fallSeconds * 20);
   }

   private void fall() {
      ticks++;
      int total = fallTicks();
      if (ticks >= total) {
         land();
         return;
      }
      int y = landing.getY() + (int)Math.ceil((topY - landing.getY()) * (1 - ticks / (double)total));
      if (y > landing.getY() && (barrel == null || barrel.getY() != y)) {
         takeBarrel();
         BlockPos pos = landing.atY(y);
         if (level.getBlockState(pos).isAir()) placeBarrel(pos);
      }
      if (ticks % 20 == 0) {
         updateBars("lands in " + DropSpot.clock(total - ticks), 1 - ticks / (float)total, BossEvent.BossBarColor.YELLOW);
      }
      if (ticks % 5 == 0) {
         particles(landing.getY() + 0.5);
         if (barrel != null) {
            level.sendParticles(ParticleTypes.FIREWORK, true, true, landing.getX() + 0.5, barrel.getY() + 1.5, landing.getZ() + 0.5, 4, 0.3, 0.3, 0.3, 0.02);
         }
      }
   }

   private void land() {
      takeBarrel();
      BlockState there = level.getBlockState(landing);
      if (!there.isAir() && !(there.canBeReplaced() && there.getFluidState().isEmpty())) {
         // Someone built on the spot while it was falling: land on top instead.
         BlockPos up = ground(landing);
         if (up == null) {
            broadcast(plain("The supply drop had nowhere to land.", ChatFormatting.RED));
            finish();
            return;
         }
         landing = up;
         topY = Math.max(topY, up.getY());
         SupplyDrop.saveState();
      }
      BarrelBlockEntity box = placeBarrel(landing);
      if (box == null) {
         finish();
         return;
      }
      List<Integer> slots = new ArrayList<>();
      for (int i = 0; i < box.getContainerSize(); i++) slots.add(i);
      for (ItemStack stack : Loot.roll(config.loot, level.registryAccess(), level.getRandom())) {
         if (slots.isEmpty()) break;
         box.setItem(slots.remove(level.getRandom().nextInt(slots.size())), stack);
      }
      box.setChanged();
      label = new ArmorStand(level, landing.getX() + 0.5, landing.getY() + 1.3, landing.getZ() + 0.5) {
         @Override
         public boolean shouldBeSaved() {
            return false; // never left behind if the server crashes
         }
      };
      label.setInvisible(true);
      label.setNoGravity(true);
      label.setPermanentlyInvulnerable(true);
      // Marker: no hitbox, so it can't get in the way of clicking the barrel.
      label.getEntityData().set(ArmorStand.DATA_CLIENT_FLAGS, (byte)ArmorStand.CLIENT_FLAG_MARKER);
      label.setCustomNameVisible(true);
      label.setCustomName(plain(NAME, ChatFormatting.GOLD));
      level.addFreshEntity(label);
      phase = Phase.LANDED;
      ticks = 0;
      level.playSound(null, landing, SoundEvents.ANVIL_LAND, SoundSource.BLOCKS, 1f, 0.8f);
      broadcast(Component.literal("The supply drop has landed! ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
         .append(plain(coords(), ChatFormatting.WHITE)).append(plain(". Gone in " + DropSpot.clock(sitTicks()) + ".", ChatFormatting.YELLOW)));
      for (ServerPlayer p : level.players()) sound(p, SoundEvents.PLAYER_LEVELUP, 1.2f);
   }

   // ------------------------------------------------------------------ on the ground

   private int sitTicks() {
      return (int)(config.despawnMinutes * 60 * 20);
   }

   private void sit() {
      ticks++;
      int left = sitTicks() - ticks;
      if (left <= 0) {
         broadcast(plain("The supply drop has disappeared.", ChatFormatting.GRAY));
         finish();
         return;
      }
      if (left == 1200) broadcast(plain("The supply drop disappears in 1 minute!", ChatFormatting.RED));
      if (ticks % 10 == 0) particles(landing.getY() + 1);
      if (ticks % 20 != 0) return;
      if (!(level.getBlockEntity(landing) instanceof BarrelBlockEntity box)) {
         barrel = null; // blown up: vanilla already spilled the loot
         broadcast(plain("The supply drop was destroyed!", ChatFormatting.RED));
         finish();
         return;
      }
      if (box.isEmpty() && box.getEntitiesWithContainerOpen().isEmpty()) {
         broadcast(plain("The supply drop has been cleaned out.", ChatFormatting.GRAY));
         finish();
         return;
      }
      label.setCustomName(plain(NAME + " ", ChatFormatting.GOLD).copy().append(plain(DropSpot.clock(left), ChatFormatting.WHITE)));
      updateBars("gone in " + DropSpot.clock(left), left / (float)sitTicks(), BossEvent.BossBarColor.GREEN);
   }

   void opened(ServerPlayer player) {
      if (firstOpener != null) return;
      firstOpener = player.getGameProfile().name();
      broadcast(plain(firstOpener + " reached the supply drop first!", ChatFormatting.YELLOW));
   }

   // ------------------------------------------------------------------ ending

   /** Removes the barrel with whatever is left in it, the label, the bars and the chunk ticket. */
   void finish() {
      if (phase == Phase.DONE) return;
      phase = Phase.DONE;
      takeBarrel();
      if (label != null) label.discard();
      bars.values().forEach(ServerBossEvent::removeAllPlayers);
      bars.clear();
      release();
      SupplyDrop.saveState();
   }

   private BarrelBlockEntity placeBarrel(BlockPos pos) {
      BlockState before = level.getBlockState(pos);
      if (!level.setBlock(pos, Blocks.BARREL.defaultBlockState(), Block.UPDATE_ALL)) return null;
      barrel = pos;
      replaced = before;
      if (!(level.getBlockEntity(pos) instanceof BarrelBlockEntity box)) return null;
      ItemStack named = new ItemStack(Items.BARREL);
      named.set(DataComponents.CUSTOM_NAME, Component.literal(NAME));
      box.applyComponentsFromItemStack(named);
      return box;
   }

   private void takeBarrel() {
      if (barrel == null) return;
      if (remove(level, barrel) && !replaced.isAir() && !(replaced.getBlock() instanceof DoublePlantBlock) && replaced.canSurvive(level, barrel)) {
         level.setBlock(barrel, replaced, Block.UPDATE_ALL);
      }
      barrel = null;
   }

   /** Deletes a supply barrel without spilling it. Leaves anything else alone. */
   static boolean remove(ServerLevel level, BlockPos pos) {
      if (!(level.getBlockEntity(pos) instanceof BarrelBlockEntity box) || box.getCustomName() == null || !NAME.equals(box.getCustomName().getString())) {
         return false;
      }
      box.clearContent();
      return level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
   }

   // ------------------------------------------------------------------ what players see

   String status() {
      return switch (phase) {
         case SEARCHING -> "A supply drop is about to be announced.";
         case FALLING -> "Supply drop at " + coords() + ", lands in " + DropSpot.clock(fallTicks() - ticks) + ".";
         case LANDED -> "Supply drop at " + coords() + ", gone in " + DropSpot.clock(sitTicks() - ticks) + ".";
         case DONE -> "The supply drop is over.";
      };
   }

   /** Each player gets their own bar, because Bedrock players often can't see coordinates and need the direction. */
   private void updateBars(String timer, float progress, BossEvent.BossBarColor color) {
      Iterator<Map.Entry<UUID, ServerBossEvent>> it = bars.entrySet().iterator();
      while (it.hasNext()) {
         Map.Entry<UUID, ServerBossEvent> e = it.next();
         if (level.players().stream().noneMatch(p -> p.getUUID().equals(e.getKey()))) {
            e.getValue().removeAllPlayers();
            it.remove();
         }
      }
      for (ServerPlayer p : level.players()) {
         ServerBossEvent bar = bars.computeIfAbsent(p.getUUID(),
            id -> new ServerBossEvent(UUID.randomUUID(), Component.empty(), color, BossEvent.BossBarOverlay.PROGRESS));
         if (!bar.getPlayers().contains(p)) { // new, or the player died or reconnected
            bar.removeAllPlayers();
            bar.addPlayer(p);
         }
         int blocks = distance(p);
         bar.setName(Component.literal(NAME + "  ").withStyle(ChatFormatting.GOLD)
            .append(plain(coords(), ChatFormatting.WHITE))
            .append(plain("  " + (blocks < 5 ? "here" : blocks + "m " + direction(p)) + "  " + timer, ChatFormatting.YELLOW)));
         bar.setColor(color);
         bar.setProgress(Math.clamp(progress, 0f, 1f));
      }
   }

   private void particles(double y) {
      level.sendParticles(ParticleTypes.CAMPFIRE_SIGNAL_SMOKE, true, true, landing.getX() + 0.5, y, landing.getZ() + 0.5, 0, 0, 0.12, 0, 1);
   }

   private void broadcast(Component text) {
      for (ServerPlayer p : level.players()) p.sendSystemMessage(text);
   }

   private static void sound(ServerPlayer p, SoundEvent sound, float pitch) {
      p.level().playSound(null, p.getX(), p.getY(), p.getZ(), sound, SoundSource.PLAYERS, 0.6f, pitch);
   }

   private String coords() {
      return landing.getX() + " " + landing.getY() + " " + landing.getZ();
   }

   private int distance(ServerPlayer p) {
      return (int)Math.round(Math.hypot(landing.getX() + 0.5 - p.getX(), landing.getZ() + 0.5 - p.getZ()));
   }

   private String direction(ServerPlayer p) {
      return DropSpot.compass(landing.getX() + 0.5 - p.getX(), landing.getZ() + 0.5 - p.getZ());
   }

   private static Component plain(String text, ChatFormatting color) {
      return Component.literal(text).withStyle(s -> s.withColor(color).withBold(false));
   }
}
