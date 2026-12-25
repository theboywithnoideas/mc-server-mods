package com.claudechat;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Decides which chat messages are for the bot, and makes replies safe to show in chat. */
final class ChatText {
   private static final Pattern TRIGGER =
         Pattern.compile("^\\s*@?(?:claude|gemini)(?![\\p{L}\\p{N}_'’-])[\\s,:;.!?]*(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

   private ChatText() {}

   /** The question, "" for a bare "claude", or null when the message isn't for the bot. */
   static String question(String message) {
      Matcher m = TRIGGER.matcher(message);
      return m.matches() ? m.group(1).strip() : null;
   }

   /** One plain line: no color codes, control characters or markdown, cut at a word near maxChars. */
   static String clean(String reply, int maxChars) {
      String s = reply.replaceAll("§.?", "")
            .replaceAll("(?m)^\\s*(#{1,6}|[-*•])\\s+", "")
            .replaceAll("\\*\\*|__|`+", "")
            .replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}\\s]+", " ")
            .replaceAll("[\\u202A-\\u202E\\u2066-\\u2069]", "")
            .strip();
      if (s.length() <= maxChars) return s;
      int cut = s.lastIndexOf(' ', maxChars - 1);
      if (cut < maxChars / 2) cut = maxChars - 1;
      if (Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
      return s.substring(0, cut).stripTrailing() + "…";
   }
}
