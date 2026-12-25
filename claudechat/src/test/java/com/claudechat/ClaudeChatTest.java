package com.claudechat;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClaudeChatTest {
   @TempDir Path dir;

   @Test void trigger() {
      assertEquals("how do i make a beacon", ChatText.question("claude how do i make a beacon"));
      assertEquals("hi", ChatText.question("  Claude, hi"));
      assertEquals("hi", ChatText.question("@CLAUDE: hi"));
      assertEquals("", ChatText.question("claude?"));
      assertEquals("hi", ChatText.question("Gemini hi"));
      for (String no : List.of("geminis", "claudes base is cool", "claude's base", "i like claude", "claudette hi", "claude_fan joined", "")) {
         assertNull(ChatText.question(no), no);
      }
   }

   @Test void cleanReply() {
      assertEquals("Hi there <Steve> bye", ChatText.clean("§cHi **there**\n<Steve> `bye`", 400));
      assertEquals("one two", ChatText.clean("- one\n- two", 400));
      String cut = ChatText.clean("word ".repeat(200), 100);
      assertTrue(cut.length() <= 100 && cut.endsWith("word…"), cut);
      assertTrue(ChatText.clean("😀".repeat(100), 51).length() <= 51);
   }

   @Test void countHoldsAcrossRestartsAndResetsDaily() throws IOException {
      Path f = dir.resolve("u.json");
      LocalDate[] day = {LocalDate.of(2026, 1, 1)};
      DailyCount c = new DailyCount(f, () -> day[0]);
      assertTrue(c.take(2));
      assertTrue(c.take(2));
      DailyCount again = new DailyCount(f, () -> day[0]);
      assertFalse(again.take(2));
      day[0] = day[0].plusDays(1);
      assertTrue(again.take(2));
      assertEquals(1, again.count());
   }

   @Test void damagedUsageFileBlocks() throws IOException {
      Path f = Files.writeString(dir.resolve("u.json"), "{oops");
      assertThrows(IOException.class, () -> new DailyCount(f, LocalDate::now).take(1));
   }

   @Test void configDefaultsAndKeys() throws IOException {
      Path f = dir.resolve("c.json");
      ChatConfig c = ChatConfig.load(f);
      assertFalse(c.hasUsableKey());
      assertEquals("gemini-3.5-flash-lite", c.model);
      Files.writeString(f, "{\"apiKey\": \" AQ.Ab_test-123 \", \"model\": \"claude-haiku-5-5\"}");
      c = ChatConfig.load(f);
      assertTrue(c.hasUsableKey());
      assertEquals("gemini-3.5-flash-lite", c.model);
      c.apiKey = "sk-ant-test_123";
      assertFalse(c.hasUsableKey());
   }

   @Test void brokenConfigIsKeptAndNotQuoted() throws IOException {
      Path f = Files.writeString(dir.resolve("c.json"), "{\"apiKey\": AQ.secret oops");
      IOException e = assertThrows(IOException.class, () -> ChatConfig.load(f));
      assertFalse(e.toString().contains("secret"));
      assertTrue(Files.readString(f).contains("secret"));
   }

   @Test void parsesAnswers() {
      GeminiApi.Answer a = GeminiApi.parse("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
            + "{\"text\":\"hmm\",\"thought\":true},{\"text\":\"hey\",\"thoughtSignature\":\"x\"}]},\"finishReason\":\"STOP\"}]}");
      assertEquals(new GeminiApi.Answer("hey", false), a);
      assertTrue(GeminiApi.parse("{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}").blocked());
      assertTrue(GeminiApi.parse("{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}").blocked());
      assertEquals(new GeminiApi.Answer("", false), GeminiApi.parse("{\"candidates\":[{\"content\":{},\"finishReason\":\"MAX_TOKENS\"}]}"));
   }

   @Test void sortsErrors() {
      String e = "{\"error\":{\"code\":0,\"message\":\"m\",\"status\":\"%s\",\"details\":[{\"x\":\"%s\"}]}}";
      assertEquals(GeminiApi.Problem.KEY, GeminiApi.error("m", 400, e.formatted("INVALID_ARGUMENT", "API_KEY_INVALID")).problem);
      assertEquals(GeminiApi.Problem.REGION, GeminiApi.error("m", 400, e.formatted("FAILED_PRECONDITION", "")).problem);
      assertEquals(GeminiApi.Problem.DAILY_LIMIT,
            GeminiApi.error("m", 429, e.formatted("RESOURCE_EXHAUSTED", "GenerateRequestsPerDayPerProjectPerModel-FreeTier")).problem);
      assertEquals(GeminiApi.Problem.RATE_LIMIT, GeminiApi.error("m", 429, "<html>").problem);
   }
}
