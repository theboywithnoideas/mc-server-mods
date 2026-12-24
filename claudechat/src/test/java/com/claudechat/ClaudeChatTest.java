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
      for (String no : List.of("claudes base is cool", "claude's base", "i like claude", "claudette hi", "claude_fan joined", "")) {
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

   @Test void budgetHoldsAcrossRestartsAndResetsDaily() throws IOException {
      Path f = dir.resolve("u.json");
      LocalDate[] day = {LocalDate.of(2026, 1, 1)};
      Budget b = new Budget(f, () -> day[0]);
      Budget.Booking first = b.book(0.4, 0.5);
      assertNotNull(first);
      assertNull(b.book(0.2, 0.5));
      b.settle(first, 0.1, true);
      Budget again = new Budget(f, () -> day[0]);
      assertEquals(0.1, again.spent(), 1e-9);
      assertEquals(1, again.answers());
      Budget.Booking late = again.book(0.3, 0.5);
      day[0] = day[0].plusDays(1);
      again.settle(late, 0.3, true);
      assertEquals(0, again.spent(), 1e-9);
   }

   @Test void damagedUsageFileBlocksSpending() throws IOException {
      Path f = Files.writeString(dir.resolve("u.json"), "{oops");
      assertThrows(IOException.class, () -> new Budget(f, LocalDate::now).book(0.01, 1));
   }

   @Test void configDefaultsAndPrices() throws IOException {
      Path f = dir.resolve("c.json");
      ChatConfig c = ChatConfig.load(f);
      assertFalse(c.hasUsableKey());
      assertEquals("claude-haiku-5-5", c.model);
      assertEquals(0.10, c.inputPrice);
      Files.writeString(f, "{\"apiKey\": \" sk-ant-test_123 \", \"model\": \"claude-new\"}");
      c = ChatConfig.load(f);
      assertTrue(c.hasUsableKey());
      assertEquals(50, c.outputPrice);
      assertEquals(10, c.cooldownSeconds);
   }

   @Test void brokenConfigIsKeptAndNotQuoted() throws IOException {
      Path f = Files.writeString(dir.resolve("c.json"), "{\"apiKey\": sk-ant-secret oops");
      IOException e = assertThrows(IOException.class, () -> ChatConfig.load(f));
      assertFalse(e.toString().contains("secret"));
      assertTrue(Files.readString(f).contains("secret"));
   }

   @Test void parsesPastThinkingBlocks() throws IOException {
      ChatConfig c = ChatConfig.load(dir.resolve("c.json"));
      ClaudeApi.Answer a = ClaudeApi.parse(c, "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"x\"},"
            + "{\"type\":\"text\",\"text\":\"hey\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1000,\"output_tokens\":200}}");
      assertEquals("hey", a.text());
      assertEquals(0.0002, a.usd(), 1e-9);
   }
}
