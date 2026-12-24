package com.claudechat;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.function.Supplier;

/**
 * Money spent today, kept in a file so restarts don't reset it. The worst case of a request is
 * booked before it is sent and corrected afterwards, so the limit can't be overshot.
 */
final class Budget {
   record Booking(String day, double usd) {}

   private static final class Saved {
      String day = "";
      double usd;
      int answers;
   }

   private final Path file;
   private final Supplier<LocalDate> clock;
   private Saved today;

   Budget(Path file, Supplier<LocalDate> clock) {
      this.file = file;
      this.clock = clock;
   }

   /** Null when the request could pass the limit. */
   synchronized Booking book(double usd, double limit) throws IOException {
      roll();
      if (today.usd + usd > limit) return null;
      today.usd += usd;
      try {
         save();
      } catch (IOException e) {
         today.usd -= usd;
         throw e;
      }
      return new Booking(today.day, usd);
   }

   synchronized void settle(Booking b, double actualUsd, boolean answered) throws IOException {
      roll();
      if (!b.day().equals(today.day)) return;
      today.usd = Math.max(0, today.usd - b.usd() + actualUsd);
      if (answered) today.answers++;
      save();
   }

   synchronized double spent() throws IOException {
      roll();
      return today.usd;
   }

   synchronized int answers() throws IOException {
      roll();
      return today.answers;
   }

   private void roll() throws IOException {
      if (today == null && Files.exists(file)) {
         Saved read;
         try {
            read = new Gson().fromJson(Files.readString(file, StandardCharsets.UTF_8), Saved.class);
         } catch (RuntimeException e) {
            read = null;
         }
         if (read == null || read.day == null || !Double.isFinite(read.usd) || read.usd < 0) {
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

   private void save() throws IOException {
      Files.createDirectories(file.toAbsolutePath().getParent());
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, new Gson().toJson(today), StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
   }
}
