package com.claudechat;

import com.claudechat.GeminiApi.Answer;
import com.claudechat.GeminiApi.ApiException;
import com.claudechat.GeminiApi.Turn;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Public chat messages that start with "claude" or "gemini" get an answer from Google Gemini, in chat. */
public final class ClaudeChat implements ModInitializer {
   private static final Logger LOG = LoggerFactory.getLogger("AIChat");
   private static final int MAX_WAITING = 5;

   private Path configFile;
   private volatile ChatConfig cfg;
   private DailyCount count;
   private GeminiApi api;
   private ThreadPoolExecutor worker;

   /** Server thread only. */
   private final Map<UUID, Long> lastAsked = new HashMap<>();
   /** Worker thread only: alternating question and answer. */
   private final Deque<Turn> memory = new ArrayDeque<>();
   private long memoryTouched;
   /** Worker thread only: labels sent instead of player names, because Google may use free tier chats. */
   private final Map<UUID, String> labels = new HashMap<>();
   /** Server thread only: players who were told where their questions go. */
   private final Set<UUID> informed = new HashSet<>();

   @Override
   public void onInitialize() {
      Path dir = FabricLoader.getInstance().getConfigDir();
      configFile = dir.resolve("claudechat.json");
      // Google resets its daily limits at midnight Pacific time.
      count = new DailyCount(dir.resolve("aichat-usage.json"), () -> LocalDate.now(ZoneId.of("America/Los_Angeles")));
      api = new GeminiApi(System.getProperty("claudechat.testUrl", "https://generativelanguage.googleapis.com"));
      reload();

      ServerLifecycleEvents.SERVER_STARTING.register(s -> {
         // One worker: answers come in the order of the questions.
         worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_WAITING),
               Thread.ofPlatform().daemon().name("ClaudeChat").factory());
      });
      ServerLifecycleEvents.SERVER_STOPPING.register(s -> worker.shutdownNow());
      ServerMessageEvents.CHAT_MESSAGE.register((message, sender, type) -> onChat(message.signedContent(), sender));
      CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> dispatcher.register(
            Commands.literal("claudechat").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                  .then(Commands.literal("status").executes(c -> {
                     c.getSource().sendSuccess(() -> Component.literal(status()), false);
                     return 1;
                  }))
                  .then(Commands.literal("reload").executes(c -> {
                     boolean ok = reload();
                     c.getSource().sendSuccess(() -> Component.literal(ok ? "Reloaded. " + status()
                           : "config/claudechat.json is broken, see the console. AI chat is off."), false);
                     return ok ? 1 : 0;
                  }))));
   }

   private boolean reload() {
      try {
         cfg = ChatConfig.load(configFile);
         LOG.info(status());
         return true;
      } catch (IOException e) {
         cfg = null;
         LOG.error("AI chat is off: {}", e.getMessage());
         return false;
      }
   }

   private String status() {
      ChatConfig c = cfg;
      if (c == null) return "AI chat is off: broken config/claudechat.json";
      String state = !c.enabled ? "off (enabled is false)"
            : c.hasUsableKey() ? "on" : "off (no valid apiKey in config/claudechat.json)";
      String spent;
      try {
         spent = count.count() + " of " + c.dailyQuestions + " questions used today";
      } catch (IOException e) {
         spent = e.getMessage();
      }
      return "AI chat is " + state + ". Model " + c.model + ", " + spent + ".";
   }

   private void onChat(String message, ServerPlayer player) {
      ChatConfig c = cfg;
      if (c == null || !c.enabled) return;
      String question = ChatText.question(message);
      if (question == null) return;
      if (!c.hasUsableKey()) {
         whisper(player, "The chat bot isn't set up on this server yet.");
         return;
      }
      long now = System.nanoTime();
      Long last = lastAsked.get(player.getUUID());
      if (last != null) {
         long left = c.cooldownSeconds - TimeUnit.NANOSECONDS.toSeconds(now - last);
         if (left > 0) {
            whisper(player, "Wait " + left + "s before asking again.");
            return;
         }
      }
      MinecraftServer server = player.level().getServer();
      UUID id = player.getUUID();
      try {
         worker.execute(() -> {
            String reply;
            try {
               reply = answer(c, id, question.isEmpty() ? "hi" : question);
            } catch (InterruptedException e) {
               return; // server is stopping
            }
            server.execute(() -> server.getPlayerList().broadcastSystemMessage(
                  Component.literal("[Gemini] ").withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(reply).withStyle(ChatFormatting.WHITE)), false));
         });
         lastAsked.put(id, now);
         if (informed.add(id)) {
            whisper(player, "Questions to the bot go to Google Gemini, and Google staff may read them. Don't share private info.");
         }
      } catch (RejectedExecutionException e) {
         whisper(player, "The chat bot is busy, try again in a moment.");
      }
   }

   private static void whisper(ServerPlayer player, String text) {
      player.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GRAY));
   }

   /** Runs on the worker. Always returns something to say. */
   private String answer(ChatConfig c, UUID player, String question) throws InterruptedException {
      if (System.nanoTime() - memoryTouched > TimeUnit.MINUTES.toNanos(c.memoryMinutes)) {
         memory.clear();
         labels.clear();
      }
      while (memory.size() > c.memoryMessages * 2) memory.removeFirst();

      String label = labels.computeIfAbsent(player, k -> "Player " + (labels.size() + 1));
      Turn asked = new Turn("user", label + ": " + question);
      List<Turn> turns = new ArrayList<>(memory);
      turns.add(asked);
      try {
         if (!count.take(c.dailyQuestions)) return "I'm out of free answers for today, ask me again tomorrow.";
         Answer a = api.ask(c, GeminiApi.body(c, system(c), turns));
         if (a.blocked()) return "I can't help with that one.";
         String text = ChatText.clean(a.text(), c.maxReplyChars);
         if (text.isEmpty()) return "I got lost in thought, try asking that again.";
         memory.addLast(asked);
         memory.addLast(new Turn("model", text));
         memoryTouched = System.nanoTime();
         return text;
      } catch (ApiException e) {
         LOG.warn("Gemini request failed: {}", e.getMessage());
         for (Throwable t : e.getSuppressed()) LOG.warn("Fallback failed too: {}", t.getMessage());
         return switch (e.problem) {
            case KEY -> "My API key doesn't work, tell the server owner.";
            case REGION -> "Google's free tier doesn't work from this server's location, tell the server owner.";
            case DAILY_LIMIT -> "I'm out of free answers for today, ask me again tomorrow.";
            case RATE_LIMIT -> "Too many questions at once, try again in a minute.";
            case SETUP -> "Something is wrong with my setup, tell the server owner to check the console.";
            case OUTAGE -> "Gemini is having trouble, try again in a bit.";
         };
      } catch (IOException e) {
         LOG.warn("Gemini request failed: {}", e.toString());
         return "I couldn't get an answer, try again in a bit.";
      }
   }

   private static String system(ChatConfig c) {
      return "You are Gemini, an AI made by Google, chatting with a group of friends in the public chat of their private Minecraft 26.3 (Java Edition) server. "
            + "Players may call you Claude out of habit. If they ask who you are, say you are Gemini. "
            + "Each user message starts with a label such as 'Player 1' that tells you who wrote it. Never repeat the label. "
            + "Your reply is shown to everyone as one chat line, so answer in one or two short sentences, under " + Math.min(c.maxReplyChars, 250)
            + " characters, as plain text without markdown, line breaks or a name in front. "
            + "Be friendly and casual, keep it suitable for all ages, and match the language of the player. "
            + "You can only talk: you can't run commands, see the world or change anything on the server, so never say that you did. "
            + "If you aren't sure about something, such as a feature of a recent Minecraft version, say so instead of guessing."
            + (c.extraInstructions.isEmpty() ? "" : "\n\n" + c.extraInstructions);
   }
}
