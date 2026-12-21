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
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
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
 * Keeps jars in mods/ in sync with a folder of a GitHub repo, listed by its manifest.json.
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
        String branch = "main";
        String path = "mods";
        String token = "";
        boolean checkOnStop = true;
        int timeoutSeconds = 30;
        String rawBase = "https://raw.githubusercontent.com";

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
            String base = cfg.rawBase.replaceAll("/+$", "") + "/" + cfg.repo + "/" + cfg.branch + "/"
                    + (cfg.path.isBlank() ? "" : cfg.path.replaceAll("^/+|/+$", "") + "/");
            HttpResponse<String> res = http.send(request(base + "manifest.json").build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IOException("GitHub answered " + res.statusCode() + " for " + base + "manifest.json"
                        + (res.statusCode() == 404 ? " (wrong repo/branch, or repo is private and \"token\" is empty)" : ""));
            }
            JsonObject manifest = JsonParser.parseString(res.body()).getAsJsonObject();
            String label = manifest.has("version") ? manifest.get("version").getAsString() : cfg.branch;
            JsonArray files = manifest.getAsJsonArray("files");

            Map<String, List<Path>> installed = installedById();
            Files.createDirectories(mods);
            Path tmpDir = mods.resolve(".modsync-tmp");
            Files.createDirectories(tmpDir);
            int changed = 0;
            try {
                for (JsonElement el : files) {
                    JsonObject f = el.getAsJsonObject();
                    String name = f.get("name").getAsString();
                    if (!name.endsWith(".jar") || name.contains("/") || name.contains("\\") || name.startsWith(".")) continue;
                    String sha = f.get("sha256").getAsString().toLowerCase(Locale.ROOT);
                    Path target = mods.resolve(name);
                    if (Files.exists(target) && sha.equals(sha256(target))) continue; // already current

                    Path tmp = tmpDir.resolve(name + ".part");
                    download(base + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"), tmp);
                    if (!sha.equals(sha256(tmp))) throw new IOException("checksum mismatch for " + name + " (GitHub cache still updating? try again in a few minutes)");
                    String id = modId(tmp);
                    if (id == null) { LOG.warn("ModSync: {} is not a Fabric mod, skipped", name); Files.deleteIfExists(tmp); continue; }

                    for (Path old : installed.getOrDefault(id, List.of())) {
                        if (old.getFileName().toString().equals(name)) continue;
                        remove(old);
                    }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    LOG.info("ModSync: installed {} ({}) from {}", name, id, label);
                    changed++;
                }
            } finally {
                deleteTree(tmpDir);
            }
            if (changed == 0) LOG.info("ModSync: mods match {} ({})", label, when);
            return changed;
        }

        private static String sha256(Path p) throws Exception {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(p)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        }

        private HttpRequest.Builder request(String url) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(Math.max(cfg.timeoutSeconds, 120)))
                    .header("Cache-Control", "no-cache")
                    .header("User-Agent", "ModSync-Fabric");
            if (cfg.token != null && !cfg.token.isBlank()) b.header("Authorization", "Bearer " + cfg.token.trim());
            return b;
        }

        private void download(String url, Path out) throws Exception {
            HttpRequest req = request(url).build();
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
