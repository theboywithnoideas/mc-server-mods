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
   private static final String MODEL = "gemini-3.5-flash-lite";

   boolean enabled = true;
   /** Google AI Studio key of a project without billing. */
   String apiKey = "";
   String model = MODEL;
   /** Used when the first model is out of free requests or down. Empty = none. */
   String fallbackModel = "gemini-3.1-flash-lite";
   int cooldownSeconds = 10;
   /** Own cap on questions per day (Pacific time, like Google's), on top of Google's free limits. */
   int dailyQuestions = 400;
   int maxReplyChars = 400;
   /** Upper limit per answer, thinking included. */
   int maxTokens = 1024;
   /** How many past questions the bot remembers, and for how long after the last one. */
   int memoryMessages = 8;
   int memoryMinutes = 10;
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
      model = model == null ? "" : model.strip();
      // Files written by version 1 name a Claude model. The name goes into a URL, so check it too.
      if (!model.matches("[A-Za-z0-9.-]+") || model.startsWith("claude")) model = MODEL;
      fallbackModel = fallbackModel == null ? "" : fallbackModel.strip();
      if (!fallbackModel.matches("[A-Za-z0-9.-]*") || fallbackModel.equals(model)) fallbackModel = "";
      extraInstructions = extraInstructions == null ? "" : extraInstructions.strip();
      cooldownSeconds = Math.clamp(cooldownSeconds, 0, 3600);
      dailyQuestions = Math.max(0, dailyQuestions);
      maxReplyChars = Math.clamp(maxReplyChars, 50, 2000);
      maxTokens = Math.clamp(maxTokens, 256, 8192);
      memoryMessages = Math.clamp(memoryMessages, 0, 30);
      memoryMinutes = Math.clamp(memoryMinutes, 0, 1440);
   }

   /**
    * Anything but plain ASCII would fail as an HTTP header, with the key in the error.
    * "sk-" keys belong to other companies (Anthropic, OpenAI) and must not be sent to Google.
    */
   boolean hasUsableKey() {
      return apiKey.matches("[A-Za-z0-9._-]{8,}") && !apiKey.startsWith("sk-");
   }
}
