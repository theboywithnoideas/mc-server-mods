package com.claudechat;

import com.claudechat.ClaudeApi.Answer;
import com.claudechat.ClaudeApi.ApiException;
import com.claudechat.ClaudeApi.Turn;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

/** Public chat messages that start with "claude" get an answer from the Claude API, in chat. */
public final class ClaudeChat implements ModInitializer {
   private static final Logger LOG = LoggerFactory.getLogger("ClaudeChat");
   private static final int MAX_WAITING = 5;

   private Path configFile;
   private volatile ChatConfig cfg;
   private Budget budget;
   private ClaudeApi api;
   private ThreadPoolExecutor worker;

   /** Server thread only. */
   private final Map<UUID, Long> lastAsked = new HashMap<>();
   /** Worker thread only: alternating question and answer. */
   private final Deque<Turn> memory = new ArrayDeque<>();
   private long memoryTouched;

   @Override
   public void onInitialize() {
      Path dir = FabricLoader.getInstance().getConfigDir();
      configFile = dir.resolve("claudechat.json");
      budget = new Budget(dir.resolve("claudechat-usage.json"), LocalDate::now);
      api = new ClaudeApi(System.getProperty("claudechat.testUrl", "https://api.anthropic.com/v1/messages"));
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
                           : "config/claudechat.json is broken, see the console. Claude chat is off."), false);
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
         LOG.error("Claude chat is off: {}", e.getMessage());
         return false;
      }
   }

   private String status() {
      ChatConfig c = cfg;
      if (c == null) return "Claude chat is off: broken config/claudechat.json";
      String state = !c.enabled ? "off (enabled is false)"
            : c.hasUsableKey() ? "on" : "off (no valid apiKey in config/claudechat.json)";
      String spent;
      try {
         spent = String.format(Locale.ROOT, "$%.4f of $%.2f spent today, %d answers", budget.spent(), c.dailyLimitUsd, budget.answers());
      } catch (IOException e) {
         spent = e.getMessage();
      }
      return "Claude chat is " + state + ". Model " + c.model + ", " + spent + ".";
   }

   private void onChat(String message, ServerPlayer player) {
      ChatConfig c = cfg;
      if (c == null || !c.enabled) return;
      String question = ChatText.question(message);
      if (question == null) return;
      if (!c.hasUsableKey()) {
         whisper(player, "Claude isn't set up on this server yet.");
         return;
      }
      long now = System.nanoTime();
      Long last = lastAsked.get(player.getUUID());
      if (last != null) {
         long left = c.cooldownSeconds - TimeUnit.NANOSECONDS.toSeconds(now - last);
         if (left > 0) {
            whisper(player, "Wait " + left + "s before asking Claude again.");
            return;
         }
      }
      MinecraftServer server = player.level().getServer();
      String name = player.getGameProfile().name();
      List<String> online = server.getPlayerList().getPlayers().stream().map(p -> p.getGameProfile().name()).limit(30).toList();
      try {
         worker.execute(() -> {
            String reply;
            try {
               reply = answer(c, name, question.isEmpty() ? "hi" : question, online);
            } catch (InterruptedException e) {
               return; // server is stopping
            }
            server.execute(() -> server.getPlayerList().broadcastSystemMessage(
                  Component.literal("[Claude] ").withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(reply).withStyle(ChatFormatting.WHITE)), false));
         });
         lastAsked.put(player.getUUID(), now);
      } catch (RejectedExecutionException e) {
         whisper(player, "Claude is busy, try again in a moment.");
      }
   }

   private static void whisper(ServerPlayer player, String text) {
      player.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GRAY));
   }

   /** Runs on the worker. Always returns something to say. */
   private String answer(ChatConfig c, String player, String question, List<String> online) throws InterruptedException {
      long now = System.nanoTime();
      if (now - memoryTouched > TimeUnit.MINUTES.toNanos(c.memoryMinutes)) memory.clear();
      while (memory.size() > c.memoryMessages * 2) memory.removeFirst();

      Turn asked = new Turn("user", player + ": " + question);
      List<Turn> turns = new ArrayList<>(memory);
      turns.add(asked);
      String body = ClaudeApi.body(c, system(c, online), turns);

      Budget.Booking booking = null;
      try {
         booking = budget.book(ClaudeApi.worstCase(c, body), c.dailyLimitUsd);
         if (booking == null) return "I've hit today's spending limit, ask me again tomorrow.";
         Answer a = api.ask(c, body);
         String text = ChatText.clean(a.text(), c.maxReplyChars);
         boolean ok = !text.isEmpty() && !a.stopReason().equals("refusal");
         budget.settle(booking, a.usd(), ok);
         if (!ok) return a.stopReason().equals("refusal") ? "I can't help with that one." : "I got lost in thought, try asking that again.";
         memory.addLast(asked);
         memory.addLast(new Turn("assistant", text));
         memoryTouched = System.nanoTime();
         return text;
      } catch (ApiException e) {
         LOG.warn("Claude request failed: {}", e.getMessage());
         refund(booking);
         return switch (e.status) {
            case 401, 403 -> "My API key doesn't work, tell the server owner.";
            case 402 -> "The API account is out of credit, tell the server owner.";
            case 429 -> "I'm being rate limited, try again in a bit.";
            case 400, 404, 413 -> "Something is wrong with my setup, tell the server owner to check the console.";
            default -> "The Claude API is having trouble, try again in a bit.";
         };
      } catch (IOException e) {
         // It may have been billed (a timeout, for example), so the booking stays.
         LOG.warn("Claude request failed: {}", e.toString());
         return "I couldn't get an answer, try again in a bit.";
      }
   }

   private void refund(Budget.Booking booking) {
      try {
         budget.settle(booking, 0, false);
      } catch (IOException e) {
         LOG.warn("Could not save claudechat-usage.json: {}", e.getMessage());
      }
   }

   private static String system(ChatConfig c, List<String> online) {
      return "You are Claude, chatting with a group of friends in the public chat of their private Minecraft 26.3 (Java Edition) server. "
            + "Each user message starts with the name of the player who wrote it. "
            + "Your reply is shown to everyone as one chat line, so answer in one or two short sentences, under " + Math.min(c.maxReplyChars, 250)
            + " characters, as plain text without markdown, line breaks or a name in front. "
            + "Be friendly and casual, and match the language of the player. "
            + "You can only talk: you can't run commands, see the world or change anything on the server, so never say that you did. "
            + "If you aren't sure about something, such as a feature of a recent Minecraft version, say so instead of guessing. "
            + "Players online now: " + (online.isEmpty() ? "unknown" : String.join(", ", online)) + "."
            + (c.extraInstructions.isEmpty() ? "" : "\n\n" + c.extraInstructions);
   }
}
