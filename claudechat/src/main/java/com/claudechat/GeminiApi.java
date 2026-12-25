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
import java.time.Duration;
import java.util.List;

/** One question to the Gemini API (generateContent). */
final class GeminiApi {
   /** Role is "user" or "model". */
   record Turn(String role, String text) {}

   /** Blocked: Google's safety filter stopped the question or the answer. */
   record Answer(String text, boolean blocked) {}

   enum Problem { KEY, REGION, DAILY_LIMIT, RATE_LIMIT, SETUP, OUTAGE }

   /** The message never contains the key. */
   static final class ApiException extends IOException {
      final Problem problem;

      ApiException(String model, int status, String detail, Problem problem) {
         super(model + " answered " + status + " " + detail + " (" + problem + ")");
         this.problem = problem;
      }
   }

   private final String base;
   private final HttpClient http =
         HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

   GeminiApi(String base) {
      this.base = base;
   }

   static String body(ChatConfig cfg, String system, List<Turn> turns) {
      JsonObject o = new JsonObject();
      o.add("systemInstruction", content(null, system));
      JsonArray contents = new JsonArray();
      for (Turn t : turns) contents.add(content(t.role(), t.text()));
      o.add("contents", contents);
      JsonObject gen = new JsonObject();
      gen.addProperty("maxOutputTokens", cfg.maxTokens);
      o.add("generationConfig", gen);
      JsonArray safety = new JsonArray();
      safety.add(filter("HARM_CATEGORY_HATE_SPEECH", "BLOCK_MEDIUM_AND_ABOVE"));
      safety.add(filter("HARM_CATEGORY_HARASSMENT", "BLOCK_MEDIUM_AND_ABOVE"));
      safety.add(filter("HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_MEDIUM_AND_ABOVE"));
      // Looser, because fighting and TNT are normal Minecraft questions.
      safety.add(filter("HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_ONLY_HIGH"));
      o.add("safetySettings", safety);
      return o.toString();
   }

   private static JsonObject content(String role, String text) {
      JsonObject part = new JsonObject();
      part.addProperty("text", text);
      JsonArray parts = new JsonArray();
      parts.add(part);
      JsonObject c = new JsonObject();
      if (role != null) c.addProperty("role", role);
      c.add("parts", parts);
      return c;
   }

   private static JsonObject filter(String category, String threshold) {
      JsonObject f = new JsonObject();
      f.addProperty("category", category);
      f.addProperty("threshold", threshold);
      return f;
   }

   /** Asks the model, then the fallback when the first one is out of requests, gone or down. */
   Answer ask(ChatConfig cfg, String body) throws IOException, InterruptedException {
      try {
         return ask(cfg, cfg.model, body);
      } catch (ApiException e) {
         if (cfg.fallbackModel.isEmpty() || e.problem == Problem.KEY || e.problem == Problem.REGION) throw e;
         try {
            return ask(cfg, cfg.fallbackModel, body);
         } catch (ApiException e2) {
            e.addSuppressed(e2);
            throw e;
         }
      }
   }

   private Answer ask(ChatConfig cfg, String model, String body) throws IOException, InterruptedException {
      HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1beta/models/" + model + ":generateContent"))
            .timeout(Duration.ofSeconds(30))
            .header("content-type", "application/json")
            .header("x-goog-api-key", cfg.apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) throw error(model, res.statusCode(), res.body());
      try {
         return parse(res.body());
      } catch (RuntimeException e) {
         throw new IOException("unexpected API response");
      }
   }

   static Answer parse(String json) {
      JsonObject o = JsonParser.parseString(json).getAsJsonObject();
      JsonArray candidates = o.getAsJsonArray("candidates");
      if (candidates == null || candidates.isEmpty()) {
         JsonObject feedback = o.getAsJsonObject("promptFeedback");
         return new Answer("", feedback != null && feedback.has("blockReason"));
      }
      JsonObject first = candidates.get(0).getAsJsonObject();
      StringBuilder text = new StringBuilder();
      JsonObject content = first.getAsJsonObject("content");
      if (content != null && content.has("parts")) {
         for (JsonElement el : content.getAsJsonArray("parts")) {
            JsonObject part = el.getAsJsonObject();
            boolean thought = part.has("thought") && part.get("thought").getAsBoolean();
            if (!thought && part.has("text")) text.append(part.get("text").getAsString());
         }
      }
      String finish = first.has("finishReason") ? first.get("finishReason").getAsString() : "";
      return new Answer(text.toString(), !finish.isEmpty() && !finish.equals("STOP") && !finish.equals("MAX_TOKENS"));
   }

   static ApiException error(String model, int status, String body) {
      String code = "";
      boolean badKey = false;
      boolean daily = false;
      try {
         JsonObject err = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("error");
         String s = err.get("status").getAsString();
         if (s.matches("[A-Z_]{1,40}")) code = s;
         String details = err.has("details") ? err.get("details").toString() : "";
         badKey = details.contains("API_KEY_INVALID");
         daily = details.contains("PerDay");
      } catch (RuntimeException e) {
         // not the usual error format; the status is enough
      }
      Problem p;
      if (status == 401 || status == 403 || badKey) p = Problem.KEY;
      else if (code.equals("FAILED_PRECONDITION")) p = Problem.REGION;
      else if (status == 429) p = daily ? Problem.DAILY_LIMIT : Problem.RATE_LIMIT;
      else if (status >= 500) p = Problem.OUTAGE;
      else p = Problem.SETUP;
      return new ApiException(model, status, code, p);
   }
}
