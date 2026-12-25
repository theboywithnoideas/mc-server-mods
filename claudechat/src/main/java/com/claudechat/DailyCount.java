package com.claudechat;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.function.Supplier;

/** Questions sent today, kept in a file so restarts don't reset it. */
final class DailyCount {
   private static final class Saved {
      String day = "";
      int questions;
   }

   private final Path file;
   private final Supplier<LocalDate> clock;
   private Saved today;

   DailyCount(Path file, Supplier<LocalDate> clock) {
      this.file = file;
      this.clock = clock;
   }

   /** Counts one question, or returns false when the limit is reached. */
   synchronized boolean take(int limit) throws IOException {
      roll();
      if (today.questions >= limit) return false;
      today.questions++;
      Files.createDirectories(file.toAbsolutePath().getParent());
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, new Gson().toJson(today), StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      return true;
   }

   synchronized int count() throws IOException {
      roll();
      return today.questions;
   }

   private void roll() throws IOException {
      if (today == null && Files.exists(file)) {
         Saved read;
         try {
            read = new Gson().fromJson(Files.readString(file, StandardCharsets.UTF_8), Saved.class);
         } catch (RuntimeException e) {
            read = null;
         }
         if (read == null || read.day == null || read.questions < 0) {
            throw new IOException(file.getFileName() + " is damaged; delete it to start counting again");
         }
         today = read;
      }
      String day = clock.get().toString();
      if (today == null || !day.equals(today.day)) {
         today = new Saved();
         today.day = day;
      }
   }
}
