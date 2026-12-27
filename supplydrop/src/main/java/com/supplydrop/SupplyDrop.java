package com.supplydrop;

import com.google.gson.Gson;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SupplyDrop implements ModInitializer {
   public static final Logger LOGGER = LoggerFactory.getLogger("SupplyDrop");
   private static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("supplydrop.json");
   private static final Gson GSON = new Gson();
   private static final int SPOTS_TO_TRY = 16;
   private static final String ULTRA = "ultra";

   private static DropConfig config = new DropConfig();
   private static MinecraftServer server;
   private static Drop drop;
   /** Ticks counted towards the next drop. Only runs while enough players are on. */
   private static int waited;
   private static boolean started;

   /** Kept in the world folder so a crash can't leave a barrel behind and a restart doesn't reset the timer. */
   private static final class State {
      int waited;
      String world;
      String name = "Supply Drop";
      int x;
      int z;
      int bottomY;
      int topY;
   }

   @Override
   public void onInitialize() {
      config = DropConfig.load(CONFIG);
      ServerLifecycleEvents.SERVER_STARTING.register(s -> {
         server = s;
         drop = null;
         waited = 0;
         started = false;
      });
      ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
         if (drop != null) drop.finish();
         drop = null;
         if (started) saveState();
      });
      ServerLifecycleEvents.SERVER_STOPPED.register(s -> server = null);
      ServerTickEvents.END_SERVER_TICK.register(SupplyDrop::tick);
      UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
         if (drop == null || player.isSpectator() || !(level instanceof ServerLevel l) || !drop.isBarrel(l, hit.getBlockPos())) return InteractionResult.PASS;
         if (drop.phase != Drop.Phase.LANDED) return InteractionResult.FAIL;
         if (drop.locked()) {
            if (player instanceof ServerPlayer p) drop.lockedMessage(p);
            return InteractionResult.FAIL;
         }
         if (player instanceof ServerPlayer p && !p.isSecondaryUseActive()) drop.opened(p);
         return InteractionResult.PASS;
      });
      PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) ->
         drop == null || !(level instanceof ServerLevel l) || !drop.isBarrel(l, pos));
      CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> dispatcher.register(Commands.literal("supplydrop")
         .executes(c -> status(c.getSource()))
         .then(Commands.literal("now").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> now(c.getSource(), null))
            .then(Commands.argument("theme", StringArgumentType.greedyString())
               .suggests((c, b) -> SharedSuggestionProvider.suggest(config.themes.stream().map(t -> t.name), b))
               .executes(c -> now(c.getSource(), StringArgumentType.getString(c, "theme")))))
         .then(Commands.literal("ultra").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> now(c.getSource(), ULTRA)))
         .then(Commands.literal("unlock").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> unlock(c.getSource())))
         .then(Commands.literal("cancel").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> cancel(c.getSource())))
         .then(Commands.literal("reload").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> {
            config = DropConfig.load(CONFIG);
            checkWorlds();
            c.getSource().sendSuccess(() -> Component.literal("Supply drop config reloaded. A drop that is already out keeps its old settings."), true);
            return 1;
         }))));
   }

   // ------------------------------------------------------------------ timer

   private static void tick(MinecraftServer s) {
      if (!started) {
         // On the first tick instead of SERVER_STARTED, because Server Worlds loads its worlds there.
         started = true;
         recover();
         checkWorlds();
      }
      if (drop != null) {
         drop.tick();
         if (drop.phase == Drop.Phase.DONE) drop = null;
      }
      if (drop != null && drop.theme.ultraRare()) return; // the next drop waits until the fight is over
      ServerLevel level = busiestWorld();
      if (level == null || players(level).size() < config.minPlayers) return;
      if (waited < intervalTicks()) waited++;
      if (waited >= intervalTicks() && drop == null) launch(level, config.pickTheme(new Random()));
   }

   private static int intervalTicks() {
      return (int)(config.intervalMinutes * 60 * 20);
   }

   private static void launch(ServerLevel level, DropConfig.Theme theme) {
      List<DropSpot.Point> where = players(level).stream().map(p -> new DropSpot.Point(p.getX(), p.getZ())).toList();
      drop = new Drop(level, config, theme, DropSpot.candidates(where, config.minDistance, config.maxDistance, SPOTS_TO_TRY, new Random()));
      waited = 0;
   }

   private static ServerLevel level(String id) {
      Identifier parsed = id == null ? null : Identifier.tryParse(id);
      return parsed == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, parsed));
   }

   private static ServerLevel busiestWorld() {
      ServerLevel best = null;
      for (String id : config.worlds) {
         ServerLevel l = level(id);
         if (l != null && (best == null || players(l).size() > players(best).size())) best = l;
      }
      return best;
   }

   /** Players who can actually go for the loot. */
   static List<ServerPlayer> players(ServerLevel level) {
      return level.players().stream().filter(p -> p.isAlive() && (p.gameMode() == GameType.SURVIVAL || p.gameMode() == GameType.ADVENTURE)).toList();
   }

   private static void checkWorlds() {
      for (String id : config.worlds) {
         if (level(id) == null) {
            LOGGER.warn("World '{}' in config/supplydrop.json doesn't exist, so it gets no drops. Loaded worlds: {}", id,
               server.levelKeys().stream().map(k -> k.identifier().toString()).toList());
         }
      }
   }

   // ------------------------------------------------------------------ commands

   private static int status(CommandSourceStack source) {
      String text;
      if (drop != null) {
         text = drop.status();
      } else {
         ServerLevel level = busiestWorld();
         int on = level == null ? 0 : players(level).size();
         text = "Next supply drop in " + DropSpot.clock(intervalTicks() - waited)
            + (on < config.minPlayers ? ". Paused until " + config.minPlayers + " players are in survival (" + on + " now)." : ".");
      }
      source.sendSuccess(() -> Component.literal(text), false);
      return 1;
   }

   private static int now(CommandSourceStack source, String name) {
      ServerLevel level = busiestWorld();
      if (drop != null) {
         source.sendFailure(Component.literal("There is already a supply drop out. Use /supplydrop cancel first."));
         return 0;
      }
      if (level == null || players(level).isEmpty()) {
         source.sendFailure(Component.literal("Nobody is playing in survival mode in the supply drop world."));
         return 0;
      }
      List<DropConfig.Theme> ultras = config.themes.stream().filter(DropConfig.Theme::ultraRare).toList();
      DropConfig.Theme theme;
      if (name == null) {
         theme = config.pickTheme(new Random());
      } else if (name.equals(ULTRA) && !ultras.isEmpty()) {
         theme = DropConfig.pick(ultras, new Random());
      } else {
         theme = config.themes.stream().filter(t -> t.name.equalsIgnoreCase(name)).findFirst().orElse(null);
      }
      if (theme == null) {
         source.sendFailure(Component.literal("Unknown drop. Pick one of: " + String.join(", ", config.themes.stream().map(t -> t.name).toList())));
         return 0;
      }
      launch(level, theme);
      source.sendSuccess(() -> Component.literal(theme.name + " on its way."), true);
      return 1;
   }

   /** Skips the guard time, for testing. */
   private static int unlock(CommandSourceStack source) {
      if (drop == null || drop.phase != Drop.Phase.LANDED || !drop.locked()) {
         source.sendFailure(Component.literal("There is no locked drop on the ground."));
         return 0;
      }
      drop.unlock();
      source.sendSuccess(() -> Component.literal("Drop unlocked."), true);
      return 1;
   }

   private static int cancel(CommandSourceStack source) {
      if (drop == null) {
         source.sendFailure(Component.literal("There is no supply drop out."));
         return 0;
      }
      drop.finish();
      drop = null;
      source.sendSuccess(() -> Component.literal("Supply drop removed."), true);
      return 1;
   }

   // ------------------------------------------------------------------ restart and crash safety

   private static Path stateFile() {
      return server.getWorldPath(LevelResource.ROOT).resolve("supplydrop-state.json");
   }

   static void saveState() {
      State st = new State();
      st.waited = waited;
      if (drop != null && drop.landing != null && drop.phase != Drop.Phase.DONE) {
         st.world = drop.level.dimension().identifier().toString();
         st.name = drop.theme.name;
         st.x = drop.landing.getX();
         st.z = drop.landing.getZ();
         st.bottomY = drop.landing.getY();
         st.topY = drop.topY();
      }
      try {
         Files.writeString(stateFile(), GSON.toJson(st));
      } catch (Exception e) {
         LOGGER.error("Could not save the supply drop state", e);
      }
   }

   private static void recover() {
      if (!Files.exists(stateFile())) return;
      try {
         State st = GSON.fromJson(Files.readString(stateFile()), State.class);
         if (st == null) return;
         waited = Math.max(0, st.waited);
         ServerLevel level = level(st.world);
         if (level == null) return;
         level.getChunk(st.x >> 4, st.z >> 4);
         for (int y = st.bottomY; y <= st.topY; y++) {
            if (Drop.remove(level, new BlockPos(st.x, y, st.z), st.name)) LOGGER.info("Removed a supply drop left over from a crash at {} {} {}", st.x, y, st.z);
         }
         saveState();
      } catch (Exception e) {
         LOGGER.error("Could not read the supply drop state", e);
      }
   }
}
