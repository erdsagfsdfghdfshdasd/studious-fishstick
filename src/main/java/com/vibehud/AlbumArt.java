package com.vibehud;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/** Turns the cover image from Windows into a Minecraft texture (square-cropped, max 128px). */
public class AlbumArt {
    private volatile Identifier id;
    private volatile int w = 64, h = 64;
    private int counter = 0;
    public volatile String status = "none";
    private volatile int accent = 0xFFC832;

    public int accent() {
        return accent;
    }

    private static int pickAccent(BufferedImage im) {
        double hx = 0, hy = 0, ws = 0, sSum = 0;
        for (int y = 0; y < im.getHeight(); y += 2) {
            for (int x = 0; x < im.getWidth(); x += 2) {
                int rgb = im.getRGB(x, y);
                float[] hsb = Color.RGBtoHSB((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, null);
                double wgt = hsb[1] * hsb[2];
                hx += Math.cos(hsb[0] * 2 * Math.PI) * wgt;
                hy += Math.sin(hsb[0] * 2 * Math.PI) * wgt;
                sSum += hsb[1] * wgt;
                ws += wgt;
            }
        }
        if (ws < 5) return 0xF0F0F0;
        double h = Math.atan2(hy, hx) / (2 * Math.PI);
        if (h < 0) h += 1;
        float s = (float) Math.min(1.0, Math.max(0.55, (sSum / ws) * 1.2));
        return Color.HSBtoRGB((float) h, s, 0.95f) & 0xFFFFFF;
    }

    public Identifier id() {
        return id;
    }

    public int width() {
        return w;
    }

    public int height() {
        return h;
    }

    private final HttpClient http = HttpClient.newHttpClient();

    /** If Windows gives no cover within 2.5 s, look one up online (Deezer search, no key needed). */
    public void fallback(MediaReader.Track t, BooleanSupplier stillCurrent) {
        CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(2500);
                if (id != null || !stillCurrent.getAsBoolean()) return;
                String q = "artist:\"" + t.artist().split(",")[0].trim() + "\" track:\"" + t.title() + "\"";
                String url = "https://api.deezer.com/search?limit=1&q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                JsonArray d = JsonParser.parseString(r.body()).getAsJsonObject().getAsJsonArray("data");
                if (d == null || d.size() == 0) {
                    status = "no cover found online";
                    return;
                }
                String cover = d.get(0).getAsJsonObject().getAsJsonObject("album").get("cover_medium").getAsString();
                HttpResponse<byte[]> img = http.send(HttpRequest.newBuilder(URI.create(cover)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (id == null && stillCurrent.getAsBoolean()) loadBytes(img.body());
            } catch (Exception e) {
                status = "cover lookup failed: " + e.getMessage();
            }
        });
    }

    public void clear() {
        accent = 0xFFC832;
        replace(null, 64, 64);
    }

    public void loadBytes(byte[] data) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(data));
            if (src == null) {
                status = "image format not readable by Java";
                return;
            }
            int side = Math.min(src.getWidth(), src.getHeight());
            BufferedImage sq = src.getSubimage((src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
            int out = Math.min(128, side);
            BufferedImage scaled = new BufferedImage(out, out, BufferedImage.TYPE_INT_ARGB);
            var g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(sq, 0, 0, out, out, null);
            g.dispose();
            accent = pickAccent(scaled);
            NativeImage img = new NativeImage(out, out, false);
            for (int y = 0; y < out; y++)
                for (int x = 0; x < out; x++)
                    img.setColorArgb(x, y, scaled.getRGB(x, y) | 0xFF000000);
            replace(img, out, out);
            status = "loaded " + out + "px";
        } catch (Exception e) {
            status = "decode failed: " + e;
        }
    }

    private void replace(NativeImage img, int iw, int ih) {
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> {
            Identifier old = id;
            if (img != null) {
                Identifier nid = Identifier.of("vibehud", "art/" + (counter++));
                NativeImageBackedTexture tex = new NativeImageBackedTexture(() -> "vibehud_art", img);
                mc.getTextureManager().registerTexture(nid, tex);
                tex.upload();
                id = nid;
                w = iw;
                h = ih;
            } else {
                id = null;
            }
            if (old != null) mc.getTextureManager().destroyTexture(old);
        });
    }
}
