package com.supplydrop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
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
import net.minecraft.world.phys.Vec3;

/** One supply drop: looks for a landing spot, falls, sits there to be looted, then disappears. */
final class Drop {
   private static final int FALL_HEIGHT = 60;
   private static final int CHUNK_TIMEOUT_TICKS = 20 * 30;
   private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

   enum Phase { SEARCHING, FALLING, LANDED, DONE }

   final ServerLevel level;
   private final DropConfig config;
   final DropConfig.Theme theme;
   private final TextColor color;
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
   /** Ultra-rare drops only: guard time still to go, and whether someone has reached the drop yet. */
   private int guardLeft;
   private boolean guardStarted;
   private boolean guarded;

   Drop(ServerLevel level, DropConfig config, DropConfig.Theme theme, List<DropSpot.Point> candidates) {
      this.level = level;
      this.config = config;
      this.theme = theme;
      this.guardLeft = (int)(theme.guardMinutes * 60 * 20);
      this.color = TextColor.parseColor(theme.color == null ? "gold" : theme.color).result().orElse(TextColor.fromLegacyFormat(ChatFormatting.GOLD));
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
      SupplyDrop.LOGGER.info("{} heading for {} in {}", theme.name, pos.toShortString(), level.dimension().identifier());
      for (ServerPlayer p : level.players()) {
         p.sendSystemMessage(ultraTag().append(Component.literal(theme.announcement + " ").withStyle(s -> s.withColor(color).withBold(true))
            .append(plain("It lands in " + DropSpot.clock(fallTicks()) + " at ", ChatFormatting.YELLOW))
            .append(plain(coords(), ChatFormatting.WHITE))
            .append(plain(", " + distance(p) + " blocks " + direction(p) + " of you.", ChatFormatting.YELLOW))));
         if (theme.special()) {
            p.connection.send(new ClientboundSetTitlesAnimationPacket(10, 60, 20));
            p.connection.send(new ClientboundSetSubtitleTextPacket(theme.ultraRare() ? plain(theme.name, color) : plain(theme.announcement, ChatFormatting.WHITE)));
            p.connection.send(new ClientboundSetTitleTextPacket(theme.ultraRare() ? plain("ULTRA RARE DROP", ChatFormatting.RED) : plain(theme.name, color)));
            sound(p, SoundEvents.ENDER_DRAGON_GROWL, 1f);
         } else {
            sound(p, SoundEvents.PLAYER_LEVELUP, 0.7f);
         }
      }
      if (theme.ultraRare()) tellOtherWorlds(ultraNews(theme.announcement + " It lands in " + DropSpot.clock(fallTicks()) + " at"));
   }

   private Component ultraNews(String text) {
      return ultraTag().append(plain(text + " ", ChatFormatting.YELLOW)).append(plain(coords(), ChatFormatting.WHITE)).append(plain(" in the survival world.", ChatFormatting.YELLOW));
   }

   private MutableComponent ultraTag() {
      return theme.ultraRare() ? Component.literal("ULTRA RARE DROP! ").withStyle(ChatFormatting.RED, ChatFormatting.BOLD) : Component.empty();
   }

   /** Ultra-rare drops are worth leaving the hub for, so players in other worlds hear about them too. */
   private void tellOtherWorlds(Component text) {
      for (ServerPlayer p : level.getServer().getPlayerList().getPlayers()) {
         if (p.level() != level) p.sendSystemMessage(text);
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
            broadcast(plain("The " + what() + " had nowhere to land.", ChatFormatting.RED));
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
      if (!locked()) fill(box); // a locked barrel stays empty, so blowing it up gains nothing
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
      label.setCustomName(plain(theme.name, color));
      level.addFreshEntity(label);
      phase = Phase.LANDED;
      ticks = 0;
      level.playSound(null, landing, SoundEvents.ANVIL_LAND, SoundSource.BLOCKS, 1f, 0.8f);
      if (theme.ultraRare()) {
         broadcast(ultraTag().append(plain("The " + what() + " has landed at ", ChatFormatting.YELLOW)).append(plain(coords(), ChatFormatting.WHITE))
            .append(plain(", but it's locked. The first player to reach it starts a " + DropSpot.clock(guardLeft) + " countdown. Guard it, then the loot is yours!", ChatFormatting.YELLOW)));
      } else {
         broadcast(Component.literal("The " + what() + " has landed! ").withStyle(s -> s.withColor(color).withBold(true))
            .append(plain(coords(), ChatFormatting.WHITE)).append(plain(". Gone in " + DropSpot.clock(sitTicks()) + ".", ChatFormatting.YELLOW)));
      }
      for (ServerPlayer p : level.players()) sound(p, SoundEvents.PLAYER_LEVELUP, 1.2f);
   }

   private void fill(BarrelBlockEntity box) {
      box.clearContent();
      List<Integer> slots = new ArrayList<>();
      for (int i = 0; i < box.getContainerSize(); i++) slots.add(i);
      for (ItemStack stack : Loot.fill(config, theme, level, landing)) {
         if (slots.isEmpty()) break;
         box.setItem(slots.remove(level.getRandom().nextInt(slots.size())), stack);
      }
      box.setChanged();
   }

   // ------------------------------------------------------------------ ultra-rare: guard it until it unlocks

   boolean locked() {
      return guardLeft > 0;
   }

   private void guard() {
      if (ticks % 10 == 0) particles(landing.getY() + 1);
      if (ticks % 20 != 0) return;
      List<ServerPlayer> near = SupplyDrop.players(level).stream()
         .filter(p -> p.position().distanceTo(Vec3.atCenterOf(landing)) <= config.guardRadius).toList();
      if (!(level.getBlockEntity(landing) instanceof BarrelBlockEntity)) {
         // Crystals and TNT are part of the fight: put the empty barrel back.
         barrel = null;
         placeBarrel(landing);
      }
      String timer;
      if (near.isEmpty()) {
         int left = sitTicks() - ticks; // only counts while nobody is there
         if (left <= 0) {
            broadcast(plain("Nobody guarded the " + what() + ", so it has disappeared.", ChatFormatting.GRAY));
            finish();
            return;
         }
         if (guarded) broadcast(plain("Nobody is guarding the " + what() + "! Its countdown is paused at " + DropSpot.clock(guardLeft) + ".", ChatFormatting.YELLOW));
         guarded = false;
         timer = guardStarted ? "paused at " + DropSpot.clock(guardLeft) : "locked, get there first";
      } else {
         ticks = 0;
         if (!guardStarted) {
            guardStarted = true;
            String who = near.getFirst().getGameProfile().name();
            broadcast(ultraTag().append(plain(who + " reached the " + what() + "! It unlocks in " + DropSpot.clock(guardLeft) + " at ", ChatFormatting.YELLOW))
               .append(plain(coords(), ChatFormatting.WHITE)).append(plain(". Go and fight for it!", ChatFormatting.YELLOW)));
            tellOtherWorlds(ultraNews(who + " is guarding the " + what() + ". It unlocks in " + DropSpot.clock(guardLeft) + " at"));
            for (ServerPlayer p : level.players()) sound(p, SoundEvents.ENDER_DRAGON_GROWL, 1.3f);
         } else if (!guarded) {
            broadcast(plain("The " + what() + " is being guarded again. It unlocks in " + DropSpot.clock(guardLeft) + ".", ChatFormatting.YELLOW));
         }
         guarded = true;
         int before = guardLeft;
         guardLeft = Math.max(0, guardLeft - 20);
         if (before > 1200 && guardLeft <= 1200) broadcast(plain("The " + what() + " unlocks in 1 minute!", ChatFormatting.RED));
         if (guardLeft == 0) {
            unlock();
            return;
         }
         timer = "unlocks in " + DropSpot.clock(guardLeft);
      }
      label.setCustomName(plain(theme.name + " ", color).copy().append(plain(timer, ChatFormatting.WHITE)));
      updateBars(timer, guardLeft / (float)(theme.guardMinutes * 60 * 20), BossEvent.BossBarColor.RED);
   }

   void unlock() {
      guardLeft = 0;
      ticks = 0;
      if (level.getBlockEntity(landing) instanceof BarrelBlockEntity box) fill(box);
      level.playSound(null, landing, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 1f, 0.8f);
      broadcast(ultraTag().append(plain("The " + what() + " is unlocked! ", ChatFormatting.GREEN)).append(plain(coords(), ChatFormatting.WHITE))
         .append(plain(". Gone in " + DropSpot.clock(sitTicks()) + ".", ChatFormatting.YELLOW)));
      for (ServerPlayer p : level.players()) sound(p, SoundEvents.PLAYER_LEVELUP, 1.2f);
   }

   void lockedMessage(ServerPlayer p) {
      p.sendOverlayMessage(plain("Locked. Guard it for " + DropSpot.clock(guardLeft) + " more.", ChatFormatting.RED));
   }

   // ------------------------------------------------------------------ on the ground

   private int sitTicks() {
      return (int)(config.despawnMinutes * 60 * 20);
   }

   private void sit() {
      ticks++;
      if (locked()) {
         guard();
         return;
      }
      int left = sitTicks() - ticks;
      if (left <= 0) {
         broadcast(plain("The " + what() + " has disappeared.", ChatFormatting.GRAY));
         finish();
         return;
      }
      if (left == 1200) broadcast(plain("The " + what() + " disappears in 1 minute!", ChatFormatting.RED));
      if (ticks % 10 == 0) particles(landing.getY() + 1);
      if (ticks % 20 != 0) return;
      if (!(level.getBlockEntity(landing) instanceof BarrelBlockEntity box)) {
         barrel = null; // blown up: vanilla already spilled the loot
         broadcast(plain("The " + what() + " was destroyed!", ChatFormatting.RED));
         finish();
         return;
      }
      if (box.isEmpty() && box.getEntitiesWithContainerOpen().isEmpty()) {
         broadcast(plain("The " + what() + " has been cleaned out.", ChatFormatting.GRAY));
         finish();
         return;
      }
      label.setCustomName(plain(theme.name + " ", color).copy().append(plain(DropSpot.clock(left), ChatFormatting.WHITE)));
      updateBars("gone in " + DropSpot.clock(left), left / (float)sitTicks(), BossEvent.BossBarColor.GREEN);
   }

   void opened(ServerPlayer player) {
      if (firstOpener != null) return;
      firstOpener = player.getGameProfile().name();
      broadcast(plain(firstOpener + " reached the " + what() + " first!", ChatFormatting.YELLOW));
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
      named.set(DataComponents.CUSTOM_NAME, Component.literal(theme.name));
      box.applyComponentsFromItemStack(named);
      return box;
   }

   private void takeBarrel() {
      if (barrel == null) return;
      if (remove(level, barrel, theme.name) && !replaced.isAir() && !(replaced.getBlock() instanceof DoublePlantBlock) && replaced.canSurvive(level, barrel)) {
         level.setBlock(barrel, replaced, Block.UPDATE_ALL);
      }
      barrel = null;
   }

   /** Deletes a supply barrel without spilling it. Leaves anything else alone. */
   static boolean remove(ServerLevel level, BlockPos pos, String name) {
      if (!(level.getBlockEntity(pos) instanceof BarrelBlockEntity box) || box.getCustomName() == null || !name.equals(box.getCustomName().getString())) {
         return false;
      }
      box.clearContent();
      return level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
   }

   // ------------------------------------------------------------------ what players see

   String status() {
      return switch (phase) {
         case SEARCHING -> "A supply drop is about to be announced.";
         case FALLING -> theme.name + " at " + coords() + ", lands in " + DropSpot.clock(fallTicks() - ticks) + ".";
         case LANDED -> locked() ? theme.name + " at " + coords() + ", locked. It unlocks after " + DropSpot.clock(guardLeft) + " more of guarding."
            : theme.name + " at " + coords() + ", gone in " + DropSpot.clock(sitTicks() - ticks) + ".";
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
         bar.setName(Component.literal(theme.name + "  ").withStyle(s -> s.withColor(this.color))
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

   private String what() {
      return theme.special() ? theme.name + " loot" : theme.name.toLowerCase(Locale.ROOT);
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

   private static Component plain(String text, TextColor color) {
      return Component.literal(text).withStyle(s -> s.withColor(color).withBold(false));
   }

   private static Component plain(String text, ChatFormatting color) {
      return Component.literal(text).withStyle(s -> s.withColor(color).withBold(false));
   }
}
