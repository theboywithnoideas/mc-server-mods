package com.claudechat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * One call to the Claude Messages API. Plain HTTP instead of the Java SDK, which would add
 * megabytes of Kotlin, OkHttp and Jackson to the server's classpath for a single request.
 */
final class ClaudeApi {
   record Turn(String role, String text) {}

   record Answer(String text, String stopReason, double usd) {}

   /** The API refused the request, so it wasn't billed. The message never contains the key. */
   static final class ApiException extends IOException {
      final int status;

      ApiException(int status, String type) {
         super("API answered " + status + " " + type);
         this.status = status;
      }
   }

   private final URI url;
   private final HttpClient http =
         HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

   ClaudeApi(String url) {
      this.url = URI.create(url);
   }

   static String body(ChatConfig cfg, String system, List<Turn> turns) {
      JsonObject o = new JsonObject();
      o.addProperty("model", cfg.model);
      o.addProperty("max_tokens", cfg.maxTokens);
      o.addProperty("system", system);
      if (!cfg.effort.isEmpty()) {
         JsonObject out = new JsonObject();
         out.addProperty("effort", cfg.effort);
         o.add("output_config", out);
      }
      JsonArray messages = new JsonArray();
      for (Turn t : turns) {
         JsonObject m = new JsonObject();
         m.addProperty("role", t.role());
         m.addProperty("content", t.text());
         messages.add(m);
      }
      o.add("messages", messages);
      return o.toString();
   }

   /** More than the request can cost: at most one token per byte, and the full answer length. */
   static double worstCase(ChatConfig cfg, String body) {
      return usd(cfg, body.getBytes(StandardCharsets.UTF_8).length, cfg.maxTokens);
   }

   private static double usd(ChatConfig cfg, long in, long out) {
      return (in * cfg.inputPrice + out * cfg.outputPrice) / 1_000_000;
   }

   Answer ask(ChatConfig cfg, String body) throws IOException, InterruptedException {
      HttpRequest req = HttpRequest.newBuilder(url)
            .timeout(Duration.ofSeconds(45))
            .header("content-type", "application/json")
            .header("x-api-key", cfg.apiKey)
            .header("anthropic-version", "2026-10-21")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() == 429 || res.statusCode() >= 500) {
         Thread.sleep(retryDelayMillis(res));
         res = http.send(req, HttpResponse.BodyHandlers.ofString());
      }
      if (res.statusCode() != 200) throw new ApiException(res.statusCode(), errorType(res.body()));
      try {
         return parse(cfg, res.body());
      } catch (RuntimeException e) {
         throw new IOException("unexpected API response");
      }
   }

   private static long retryDelayMillis(HttpResponse<?> res) {
      try {
         double s = Double.parseDouble(res.headers().firstValue("retry-after").orElse("1.5"));
         return (long) (Math.clamp(s, 0.5, 5) * 1000);
      } catch (NumberFormatException e) {
         return 1500;
      }
   }

   static Answer parse(ChatConfig cfg, String json) {
      JsonObject o = JsonParser.parseString(json).getAsJsonObject();
      StringBuilder text = new StringBuilder();
      for (JsonElement el : o.getAsJsonArray("content")) {
         JsonObject block = el.getAsJsonObject();
         if (block.get("type").getAsString().equals("text")) text.append(block.get("text").getAsString());
      }
      JsonObject usage = o.getAsJsonObject("usage");
      JsonElement stop = o.get("stop_reason");
      return new Answer(text.toString(), stop == null || stop.isJsonNull() ? "" : stop.getAsString(),
            usd(cfg, usage.get("input_tokens").getAsLong(), usage.get("output_tokens").getAsLong()));
   }

   private static String errorType(String body) {
      try {
         String t = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("error").get("type").getAsString();
         return t.matches("[a-z_]{1,40}") ? t : "";
      } catch (RuntimeException e) {
         return "";
      }
   }
}
