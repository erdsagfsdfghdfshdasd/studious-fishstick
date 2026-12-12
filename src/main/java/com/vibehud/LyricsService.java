package com.vibehud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fetches time-synced lyrics from LRCLIB (free, no key). Results are cached and failed lookups retried. */
public class LyricsService {
    public record Line(long startMs, String text) {
    }

    private static final Pattern TS = Pattern.compile("\\[(\\d{1,2}):(\\d{2}(?:\\.\\d{1,3})?)]");
    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, List<Line>> cache = new ConcurrentHashMap<>();
    private volatile List<Line> lines = List.of();
    private volatile String forTrack = "";
    public volatile String status = "idle";

    public List<Line> lines() {
        return lines;
    }

    public void load(MediaReader.Track t) {
        String id = t.id();
        forTrack = id;
        List<Line> hit = cache.get(id);
        if (hit != null) {
            lines = hit;
            status = hit.isEmpty() ? "no synced lyrics exist for this song" : "ready (" + hit.size() + " lines, cached)";
            return;
        }
        lines = List.of();
        status = "loading...";
        CompletableFuture.runAsync(() -> {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    List<Line> r = fetch(t);
                    cache.put(id, r);
                    if (id.equals(forTrack)) {
                        lines = r;
                        status = r.isEmpty() ? "no synced lyrics exist for this song" : "ready (" + r.size() + " lines)";
                    }
                    return;
                } catch (Exception e) {
                    if (id.equals(forTrack)) status = "lookup failed (" + e.getMessage() + "), retrying";
                    try {
                        Thread.sleep(2000L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
            if (id.equals(forTrack)) status = "lyrics lookup failed (no internet / LRCLIB down?)";
        });
    }

    /** Index of the line active at the given time, or -1 before the first line. */
    public int indexAt(long ms) {
        List<Line> l = lines;
        int lo = 0, hi = l.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (l.get(mid).startMs() <= ms) {
                ans = mid;
                lo = mid + 1;
            } else hi = mid - 1;
        }
        return ans;
    }

    private List<Line> fetch(MediaReader.Track t) throws Exception {
        String get = "https://lrclib.net/api/get?track_name=" + enc(t.title())
                + "&artist_name=" + enc(t.artist())
                + "&album_name=" + enc(t.album())
                + (t.durationMs() > 0 ? "&duration=" + (t.durationMs() / 1000) : "");
        HttpResponse<String> res = http.send(req(get), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 200) {
            String synced = synced(JsonParser.parseString(res.body()).getAsJsonObject());
            if (synced != null) return parse(synced);
        } else if (res.statusCode() >= 500 || res.statusCode() == 429) {
            throw new RuntimeException("HTTP " + res.statusCode());
        }

        String firstArtist = t.artist().split(",")[0].trim();
        String search = "https://lrclib.net/api/search?track_name=" + enc(t.title()) + "&artist_name=" + enc(firstArtist);
        res = http.send(req(search), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 200) {
            JsonArray arr = JsonParser.parseString(res.body()).getAsJsonArray();
            for (JsonElement e : arr) {
                String synced = synced(e.getAsJsonObject());
                if (synced != null) return parse(synced);
            }
        } else if (res.statusCode() >= 500 || res.statusCode() == 429) {
            throw new RuntimeException("HTTP " + res.statusCode());
        }

        // last resort: search by title only (artist tags from browsers are often wrong)
        String loose = "https://lrclib.net/api/search?q=" + enc(t.artist() + " " + t.title());
        res = http.send(req(loose), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 200) {
            JsonArray arr = JsonParser.parseString(res.body()).getAsJsonArray();
            for (JsonElement e : arr) {
                String synced = synced(e.getAsJsonObject());
                if (synced != null) return parse(synced);
            }
        }
        return List.of();
    }

    private static String synced(JsonObject o) {
        if (!o.has("syncedLyrics") || o.get("syncedLyrics").isJsonNull()) return null;
        String s = o.get("syncedLyrics").getAsString();
        return s.isBlank() ? null : s;
    }

    private HttpRequest req(String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "VibeHUD/1.0 (Minecraft Fabric mod)")
                .GET().build();
    }

    static List<Line> parse(String lrc) {
        List<Line> out = new ArrayList<>();
        for (String raw : lrc.split("\\r?\\n")) {
            Matcher m = TS.matcher(raw);
            List<Long> times = new ArrayList<>();
            int end = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                double sec = Double.parseDouble(m.group(2));
                times.add((long) (min * 60_000 + sec * 1000));
                end = m.end();
            }
            if (times.isEmpty()) continue;
            String text = raw.substring(end).trim();
            for (long ts : times) out.add(new Line(ts, text));
        }
        out.sort(Comparator.comparingLong(Line::startMs));
        return merge(out);
    }

    /** Joins very short consecutive lines (4 words or fewer) into one natural phrase so lyrics are not shown in tiny chunks. */
    static List<Line> merge(List<Line> in) {
        List<Line> out = new ArrayList<>();
        int i = 0;
        while (i < in.size()) {
            Line a = in.get(i);
            if (a.text().isBlank()) {
                out.add(a);
                i++;
                continue;
            }
            String text = a.text();
            int j = i + 1;
            while (j < in.size()) {
                Line b = in.get(j);
                boolean shortNow = text.split("\\s+").length <= 4 || text.length() < 20;
                long gap = b.startMs() - in.get(j - 1).startMs();
                if (b.text().isBlank() || !shortNow || gap > 3200 || text.length() + 1 + b.text().length() > 56) break;
                text = text + " " + b.text();
                j++;
            }
            out.add(new Line(a.startMs(), text));
            i = j;
        }
        return out;
    }

    private static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }
}
