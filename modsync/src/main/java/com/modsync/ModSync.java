package com.modsync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Keeps jars in mods/ in sync with the assets of a GitHub release.
 * Runs when the server starts (changes apply on the next start) and again when it stops,
 * so a single restart picks up anything published before it.
 */
public final class ModSync implements PreLaunchEntrypoint {
    static final Logger LOG = LoggerFactory.getLogger("ModSync");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Object LOCK = new Object();

    @Override
    public void onPreLaunch() {
        if (FabricLoader.getInstance().getEnvironmentType() != EnvType.SERVER) return;
        Path gameDir = FabricLoader.getInstance().getGameDir();
        Config cfg = Config.load(gameDir.resolve("config").resolve("modsync.json"));
        if (!cfg.enabled) { LOG.info("ModSync is disabled in config/modsync.json"); return; }
        if (cfg.repo == null || cfg.repo.isBlank() || !cfg.repo.contains("/")) {
            LOG.warn("ModSync: set \"repo\" in config/modsync.json (owner/name)"); return;
        }
        Path mods = gameDir.resolve("mods");
        int changed = run(cfg, mods, "startup");
        if (changed > 0) LOG.warn("ModSync: {} mod(s) updated on disk. Restart the server again to load them.", changed);
        if (cfg.checkOnStop) {
            Thread hook = new Thread(() -> {
                int n = run(cfg, mods, "shutdown");
                if (n > 0) LOG.info("ModSync: {} mod(s) updated; they load on the next start.", n);
            }, "ModSync-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
        }
    }

    /** Returns the number of jars added or replaced. Never throws. */
    static int run(Config cfg, Path mods, String when) {
        synchronized (LOCK) {
            try {
                return new Syncer(cfg, mods).sync(when);
            } catch (Throwable t) {
                LOG.error("ModSync: update check failed ({}): {}", when, t.toString());
                return 0;
            }
        }
    }

    static final class Config {
        boolean enabled = true;
        String repo = "theboywithnoideas/mc-server-mods";
        String tag = "latest";
        String token = "";
        boolean checkOnStop = true;
        int timeoutSeconds = 30;
        String apiBase = "https://api.github.com";

        static Config load(Path file) {
            Config c = new Config();
            try {
                if (Files.exists(file)) {
                    try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                        Config read = GSON.fromJson(r, Config.class);
                        if (read != null) c = read;
                    }
                }
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(c), StandardCharsets.UTF_8);
            } catch (Exception e) {
                LOG.error("ModSync: could not read {}: {}", file, e.toString());
            }
            return c;
        }
    }

    static final class Syncer {
        private final Config cfg;
        private final Path mods;
        private final HttpClient http;

        Syncer(Config cfg, Path mods) {
            this.cfg = cfg;
            this.mods = mods;
            this.http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(cfg.timeoutSeconds))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        int sync(String when) throws Exception {
            String api = cfg.apiBase.replaceAll("/+$", "") + "/repos/" + cfg.repo + "/releases/"
                    + ("latest".equals(cfg.tag) ? "latest" : "tags/" + cfg.tag);
            HttpResponse<String> res = http.send(apiRequest(api, "application/vnd.github+json").build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IOException("GitHub answered " + res.statusCode() + " for " + api
                        + (res.statusCode() == 404 ? " (repo private or no release yet? set \"token\")" : ""));
            }
            JsonObject release = JsonParser.parseString(res.body()).getAsJsonObject();
            String tagName = release.has("tag_name") ? release.get("tag_name").getAsString() : "?";
            JsonArray assets = release.getAsJsonArray("assets");

            Map<String, List<Path>> installed = installedById();
            Files.createDirectories(mods);
            Path tmpDir = mods.resolve(".modsync-tmp");
            Files.createDirectories(tmpDir);
            int changed = 0;
            try {
                for (JsonElement el : assets) {
                    JsonObject a = el.getAsJsonObject();
                    String name = a.get("name").getAsString();
                    if (!name.endsWith(".jar") || name.contains("/") || name.contains("\\") || name.startsWith(".")) continue;
                    long size = a.get("size").getAsLong();
                    Path target = mods.resolve(name);
                    if (Files.exists(target) && Files.size(target) == size) continue; // already current

                    Path tmp = tmpDir.resolve(name + ".part");
                    download(a.get("url").getAsString(), tmp);
                    if (Files.size(tmp) != size) throw new IOException("size mismatch for " + name);
                    String id = modId(tmp);
                    if (id == null) { LOG.warn("ModSync: {} is not a Fabric mod, skipped", name); Files.deleteIfExists(tmp); continue; }

                    for (Path old : installed.getOrDefault(id, List.of())) {
                        if (old.getFileName().toString().equals(name)) continue;
                        remove(old);
                    }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    LOG.info("ModSync: installed {} ({}) from release {}", name, id, tagName);
                    changed++;
                }
            } finally {
                deleteTree(tmpDir);
            }
            if (changed == 0) LOG.info("ModSync: mods match release {} ({})", tagName, when);
            return changed;
        }

        private HttpRequest.Builder apiRequest(String url, String accept) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.timeoutSeconds))
                    .header("Accept", accept)
                    .header("User-Agent", "ModSync-Fabric")
                    .header("X-GitHub-Api-Version", "2022-11-28");
            if (cfg.token != null && !cfg.token.isBlank()) b.header("Authorization", "Bearer " + cfg.token.trim());
            return b;
        }

        private void download(String assetApiUrl, Path out) throws Exception {
            HttpRequest req = apiRequest(assetApiUrl, "application/octet-stream").build();
            for (int hop = 0; hop < 5; hop++) {
                HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int code = r.statusCode();
                if (code >= 300 && code < 400) {
                    r.body().close();
                    String loc = r.headers().firstValue("Location").orElseThrow(() -> new IOException("redirect without Location"));
                    // The storage host must not receive the GitHub token.
                    req = HttpRequest.newBuilder(URI.create(loc)).timeout(Duration.ofSeconds(120))
                            .header("User-Agent", "ModSync-Fabric").build();
                    continue;
                }
                if (code != 200) { r.body().close(); throw new IOException("download answered " + code); }
                try (InputStream in = r.body()) {
                    Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            }
            throw new IOException("too many redirects");
        }

        private Map<String, List<Path>> installedById() throws IOException {
            Map<String, List<Path>> m = new HashMap<>();
            if (!Files.isDirectory(mods)) return m;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(mods, "*.jar")) {
                for (Path p : ds) {
                    String id = modId(p);
                    if (id != null) m.computeIfAbsent(id, k -> new ArrayList<>()).add(p);
                }
            }
            return m;
        }

        private static String modId(Path jar) {
            try (ZipFile z = new ZipFile(jar.toFile())) {
                ZipEntry e = z.getEntry("fabric.mod.json");
                if (e == null) return null;
                try (Reader r = new InputStreamReader(z.getInputStream(e), StandardCharsets.UTF_8)) {
                    JsonObject o = JsonParser.parseReader(r).getAsJsonObject();
                    return o.has("id") ? o.get("id").getAsString() : null;
                }
            } catch (Exception ex) {
                return null;
            }
        }

        private static void remove(Path old) {
            try {
                Files.delete(old);
                LOG.info("ModSync: removed old {}", old.getFileName());
            } catch (IOException e) {
                // Windows keeps loaded jars locked; renaming stops Fabric from loading it next time.
                try {
                    Files.move(old, old.resolveSibling(old.getFileName() + ".old"), StandardCopyOption.REPLACE_EXISTING);
                    LOG.info("ModSync: disabled old {}", old.getFileName());
                } catch (IOException e2) {
                    LOG.error("ModSync: could not remove old {}: {}", old.getFileName(), e2.toString());
                }
            }
        }

        private static void deleteTree(Path dir) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path p : ds) Files.deleteIfExists(p);
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
        }
    }
}
