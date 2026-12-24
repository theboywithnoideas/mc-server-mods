package com.claudechat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/** config/claudechat.json. The API key is only ever read from there. */
final class ChatConfig {
   private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

   boolean enabled = true;
   String apiKey = "";
   String model = "claude-haiku-5-5";
   /** Thinking effort (low, medium, high). Leave empty for models without it. */
   String effort = "low";
   int cooldownSeconds = 10;
   double dailyLimitUsd = 0.50;
   int maxReplyChars = 400;
   /** Upper limit per answer, thinking included. */
   int maxTokens = 1024;
   /** How many past questions Claude remembers, and for how long after the last one. */
   int memoryMessages = 8;
   int memoryMinutes = 10;
   /** USD per million tokens. 0 = built-in price of the model. */
   double inputPrice = 0;
   double outputPrice = 0;
   String extraInstructions = "";

   /** Creates the file on first use. A broken file throws and is never overwritten. */
   static ChatConfig load(Path file) throws IOException {
      if (!Files.exists(file)) {
         Files.createDirectories(file.toAbsolutePath().getParent());
         Files.writeString(file, GSON.toJson(new ChatConfig()), StandardCharsets.UTF_8);
      }
      try {
         Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
      } catch (UnsupportedOperationException | IOException ignored) {
      }
      ChatConfig c;
      try {
         c = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), ChatConfig.class);
      } catch (RuntimeException e) {
         // The parser's message can quote the file, and the file holds the key.
         throw new IOException(file.getFileName() + " is not valid JSON");
      }
      if (c == null) throw new IOException(file.getFileName() + " is empty");
      c.fix();
      return c;
   }

   private void fix() {
      apiKey = apiKey == null ? "" : apiKey.strip();
      model = model == null || model.isBlank() ? "claude-haiku-5-5" : model.strip();
      effort = effort == null ? "" : effort.strip();
      extraInstructions = extraInstructions == null ? "" : extraInstructions.strip();
      cooldownSeconds = Math.clamp(cooldownSeconds, 0, 3600);
      dailyLimitUsd = Double.isFinite(dailyLimitUsd) ? Math.max(0, dailyLimitUsd) : 0;
      maxReplyChars = Math.clamp(maxReplyChars, 50, 2000);
      maxTokens = Math.clamp(maxTokens, 256, 8192);
      memoryMessages = Math.clamp(memoryMessages, 0, 30);
      memoryMinutes = Math.clamp(memoryMinutes, 0, 1440);
      double[] p = builtInPrice(model);
      if (!(inputPrice > 0)) inputPrice = p[0];
      if (!(outputPrice > 0)) outputPrice = p[1];
   }

   private static double[] builtInPrice(String model) {
      return switch (model) {
         case "claude-haiku-5-5" -> new double[] {0.10, 0.50};
         case "claude-haiku-4-5" -> new double[] {1, 5};
         case "claude-sonnet-5-6", "claude-sonnet-5-5" -> new double[] {2, 10};
         case "claude-opus-5-6", "claude-opus-5-5" -> new double[] {4, 20};
         default -> new double[] {10, 50}; // unknown: assume expensive, so the daily limit still holds
      };
   }

   /** Keys are plain ASCII. Anything else would fail as an HTTP header, with the key in the error. */
   boolean hasUsableKey() {
      return apiKey.matches("[A-Za-z0-9_-]{8,}");
   }
}
