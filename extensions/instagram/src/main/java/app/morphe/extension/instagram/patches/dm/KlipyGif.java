/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.instagram.patches.dm;

import android.content.ClipDescription;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.InputContentInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.morphe.extension.instagram.utils.Pref;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Searches Klipy instead of Giphy for the GIF picker, and sends what was picked.
 *
 * Search: Instagram asks its own backend for GIFs and parses the answer into Giphy models. Both Giphy
 * providers build those models with the parser of Instagram's Giphy response shape, so this hook
 * searches Klipy, writes the results in that Giphy shape and lets Instagram parse them as if Giphy
 * had answered. Any failure leaves the original results in place.
 *
 * Send: Instagram sends a picked GIF by its Giphy id and lets its server fetch the media, which no
 * Klipy id can satisfy. Instead the picked GIF's bytes are downloaded and handed to the composer's
 * paste path as if the keyboard had committed them, which uploads them as animated media (the route
 * the "Send keyboard GIFs" patch uses).
 */
@SuppressWarnings("unused")
public final class KlipyGif {

    private static final String BASE_URL = "https://api.klipy.com/api/v1/";
    private static final int PER_PAGE = 24;
    /** Instagram rejects animated media over sixteen million bytes. */
    private static final long MAX_BYTES = 16_000_000L;
    private static final int TIMEOUT_MS = 8000;
    private static final int MAX_SERVED = 300;

    /** Klipy item id to the GIF url it was served with, for the send. */
    private static final Map<String, String> SERVED = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_SERVED;
        }
    };

    /** The composer's listener for keyboard content, remembered when a chat opens. */
    private static volatile Object pasteListener;

    /** Giphy image variants Instagram's parser reads, filled from one Klipy tier each. */
    private static final String[] VARIANTS = {
            "fixed_height", "downsampled", "fixed_height_downsampled", "downsized",
            "original", "fixed_height_still"
    };

    private KlipyGif() {
    }

    /**
     * Injection point, at the start of Instagram's Giphy provider response mapper.
     *
     * @param response The parsed provider response (the Giphy or Meta response model).
     * @param source   The GIF source enum of the request.
     * @param query    The search text, empty for trending.
     */
    public static void overrideResults(Object response, Object source, String query) {
        if (response == null || !Pref.klipyGifs()) return;
        if (!isGifSource(source)) return;

        String key = Pref.klipyApiKey();
        if (key.isEmpty()) return;

        try {
            List<Object> items = search(key, query);
            if (items.isEmpty()) return;
            apply(response, items);
        } catch (Throwable ex) {
            Logger.printException(() -> "Klipy GIF search failed, keeping the original results", ex);
        }
    }

    /** The source enum name of a GIF tab; stickers stay on Giphy. */
    private static boolean isGifSource(Object source) {
        if (source == null) return false;
        try {
            for (Field field : source.getClass().getFields()) {
                if (field.getType() != String.class) continue;
                String value = (String) field.get(source);
                if (value != null) return value.endsWith("gifs");
            }
        } catch (Throwable ignored) {
            // Fall through: an unknown source is left alone.
        }
        return false;
    }

    private static List<Object> search(String key, String query) throws Exception {
        String trimmed = query == null ? "" : query.trim();
        boolean trending = trimmed.isEmpty();
        StringBuilder url = new StringBuilder(BASE_URL)
                .append(URLEncoder.encode(key, "UTF-8"))
                .append(trending ? "/gifs/trending" : "/gifs/search")
                .append("?per_page=").append(PER_PAGE)
                .append("&rating=g&content_filter=high");
        if (!trending) {
            url.append("&q=").append(URLEncoder.encode(trimmed, "UTF-8"));
        }

        String body = get(url.toString());
        JSONObject root = new JSONObject(body);
        if (!root.optBoolean("result")) {
            throw new IOException("Klipy answered without a result: " + body.length() + " bytes");
        }
        JSONArray results = root.getJSONObject("data").getJSONArray("data");

        JSONArray out = new JSONArray();
        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.optJSONObject(i);
            if (item == null || !"gif".equals(item.optString("type"))) continue;
            JSONObject entry = toGiphyItem(item);
            if (entry == null) continue;
            out.put(entry);
            remember(item.optString("id"), item);
        }
        if (out.length() == 0) return new ArrayList<>();

        JSONObject giphy = new JSONObject();
        giphy.put("data", out);
        giphy.put("meta", new JSONObject().put("status", 200).put("msg", "OK"));
        return parseGiphy(giphy.toString());
    }

    /** Remembers the GIF url of an item Instagram is about to show, for the send. */
    private static void remember(String id, JSONObject item) {
        try {
            if (id == null || id.isEmpty()) return;
            JSONObject tier = pickTier(item);
            if (tier == null) return;
            JSONObject gif = tier.optJSONObject("gif");
            if (gif == null) return;
            String url = gif.optString("url");
            if (url.isEmpty()) return;
            synchronized (SERVED) {
                SERVED.put(id, url);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "Could not remember a Klipy GIF", ex);
        }
    }

    /** The smallest Klipy tier Instagram accepts; md unless its GIF is over the upload limit. */
    private static JSONObject pickTier(JSONObject item) {
        JSONObject file = item.optJSONObject("file");
        if (file == null) return null;
        for (String name : new String[]{"md", "sm", "hd", "xs"}) {
            JSONObject candidate = file.optJSONObject(name);
            if (candidate == null) continue;
            JSONObject gif = candidate.optJSONObject("gif");
            if (gif == null || gif.optString("url").isEmpty()) continue;
            if (gif.optLong("size") > MAX_BYTES) continue;
            return candidate;
        }
        return null;
    }

    /** One Klipy result written the way Instagram's Giphy response parser expects it. */
    private static JSONObject toGiphyItem(JSONObject item) {
        JSONObject tier = pickTier(item);
        if (tier == null) return null;

        JSONObject images = new JSONObject();
        try {
            for (String variant : VARIANTS) {
                JSONObject media = media(tier);
                if (media != null) images.put(variant, media);
            }
            if (!images.has("fixed_height")) return null;

            JSONObject out = new JSONObject();
            out.put("id", String.valueOf(item.get("id")));
            String title = item.optString("title", "");
            out.put("title", title);
            out.put("alt_text", title);
            out.put("is_sticker", false);
            out.put("images", images);
            return out;
        } catch (Throwable ex) {
            Logger.printException(() -> "Could not convert a Klipy item", ex);
            return null;
        }
    }

    /** A Giphy image object: still URL, still size, mp4 and webp renditions with their sizes. */
    private static JSONObject media(JSONObject tier) throws Exception {
        JSONObject gif = tier.optJSONObject("gif");
        if (gif == null) return null;
        String gifUrl = gif.optString("url");
        if (gifUrl.isEmpty()) return null;

        JSONObject media = new JSONObject();
        media.put("url", gifUrl);
        media.put("width", gif.optInt("width"));
        media.put("height", gif.optInt("height"));
        media.put("size", gif.optLong("size"));

        JSONObject mp4 = tier.optJSONObject("mp4");
        if (mp4 != null && !mp4.optString("url").isEmpty()) {
            media.put("mp4", mp4.optString("url"));
            media.put("mp4_size", mp4.optLong("size"));
        }
        JSONObject webp = tier.optJSONObject("webp");
        if (webp != null && !webp.optString("url").isEmpty()) {
            media.put("webp", webp.optString("url"));
            media.put("webp_size", webp.optLong("size"));
        }
        return media;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            if (code != 200) {
                throw new IOException("Klipy answered HTTP " + code);
            }
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Runs Instagram's own Giphy response parser over the synthetic response. */
    private static List<Object> parseGiphy(String json) throws Exception {
        Class<?> readerClass = Class.forName("X.07QP");
        Object reader = Class.forName("X.02cx")
                .getMethod("A00", String.class)
                .invoke(null, json);
        Class<?> parserClass = Class.forName("X.0sQE");
        Object parser = parserClass.getField("A00").get(null);
        Object parsed = parserClass.getMethod("parseFromJsonParser", readerClass)
                .invoke(parser, reader);
        Object items = parsed.getClass().getField("A01").get(parsed);
        List<?> list = (List<?>) items;
        if (list == null) throw new IOException("Instagram parsed no Klipy items");
        return new ArrayList<>(list);
    }

    /** Hands the parsed items to the provider response Instagram is about to map. */
    private static void apply(Object response, List<Object> items) throws Exception {
        Class<?> type = response.getClass();

        Field boxField = boxField(type);
        if (boxField != null) {
            Object box = boxField.get(response);
            if (box == null) {
                java.lang.reflect.Constructor<?> constructor = boxField.getType().getDeclaredConstructor();
                constructor.setAccessible(true);
                box = constructor.newInstance();
                boxField.set(response, box);
            }
            box.getClass().getField("A04").set(box, items);
            return;
        }

        Field listField = type.getField("A01");
        listField.set(response, items);
    }

    /** The Meta response holds a nested model of per-source lists; its field is not a List. */
    private static Field boxField(Class<?> type) {
        try {
            Field field = type.getField("A02");
            if (!List.class.isAssignableFrom(field.getType())) return field;
        } catch (Throwable ignored) {
            // Not the Meta response.
        }
        return null;
    }

    /**
     * Injection point, in the constructor of the composer's keyboard-content listener.
     */
    public static void rememberPasteListener(Object listener) {
        if (listener != null) pasteListener = listener;
    }

    /**
     * Injection point, at the start of the tray's action dispatcher.
     *
     * @param actions The list of tray actions about to run.
     * @return Whether the tapped GIF was a Klipy one and is being sent another way.
     */
    public static boolean interceptTraySend(Object actions) {
        if (actions == null || !Pref.klipyGifs()) return false;
        try {
            final String url = klipyUrlOf(actions);
            if (url == null) return false;

            final Object listener = pasteListener;
            if (listener == null) return false;

            Thread thread = new Thread(() -> sendThroughPaste(listener, url), "klipy-gif-send");
            thread.setDaemon(true);
            thread.start();
            return true;
        } catch (Throwable ex) {
            Logger.printException(() -> "Could not hand a Klipy GIF to the paste path", ex);
            return false;
        }
    }

    /**
     * The GIF url of a tapped Klipy GIF, or null for every other tray action.
     *
     * The action wraps an event, which wraps the tapped item, which holds the GIF to send.
     */
    private static String klipyUrlOf(Object actions) {
        if (!(actions instanceof Iterable)) return null;
        for (Object action : (Iterable<?>) actions) {
            try {
                Object event = field(action, "A01");
                Object wrapper = field(event, "A00");
                Object item = field(wrapper, "A01");
                Object send = field(item, "A01");
                Object id = field(send, "A06");
                if (!(id instanceof String)) continue;
                String url;
                synchronized (SERVED) {
                    url = SERVED.get(id);
                }
                if (url != null) return url;
            } catch (Throwable ignored) {
                // Not a GIF action.
            }
        }
        return null;
    }

    /** Downloads the GIF and commits it to the composer as if the keyboard had sent it. */
    private static void sendThroughPaste(Object listener, String gifUrl) {
        File file = null;
        try {
            byte[] bytes = download(gifUrl);
            if (bytes == null) return;

            file = new File(Utils.getContext().getCacheDir(),
                    "klipy_gif_" + System.currentTimeMillis() + ".gif");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }

            final File target = file;
            final Uri uri = Uri.fromFile(target);
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    commit(listener, uri);
                } catch (Throwable ex) {
                    Logger.printException(() -> "Could not commit the Klipy GIF", ex);
                }
            });
            file = null;

            final File cleanup = target;
            new Handler(Looper.getMainLooper()).postDelayed(cleanup::delete, 60_000L);
        } catch (Throwable ex) {
            Logger.printException(() -> "Could not download the Klipy GIF", ex);
        } finally {
            if (file != null) file.delete();
        }
    }

    /** Builds Instagram's content objects around the file and runs the paste listener. */
    private static void commit(Object listener, Uri uri) throws Exception {
        InputContentInfo info = new InputContentInfo(
                uri, new ClipDescription("gif", new String[]{"image/gif"}), null);
        Object content = allocate("X.00Zs");
        content.getClass().getField("A00").set(content, info);
        Object wrapper = allocate("X.00Zu");
        wrapper.getClass().getField("A00").set(wrapper, content);

        for (Method method : listener.getClass().getMethods()) {
            if (method.getParameterCount() != 1) continue;
            if (method.getReturnType() != boolean.class) continue;
            if (!method.getParameterTypes()[0].isInstance(wrapper)) continue;
            method.invoke(listener, wrapper);
            return;
        }
        Logger.printInfo(() -> "The composer's paste listener has no content method");
    }

    private static byte[] download(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (connection.getResponseCode() != 200) return null;
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    if (out.size() > MAX_BYTES) return null;
                }
                byte[] data = out.toByteArray();
                boolean gif = data.length > 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F';
                return gif ? data : null;
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Reads a public field of a runtime object, or null when it has none. */
    private static Object field(Object object, String name) {
        if (object == null) return null;
        try {
            Field declared = object.getClass().getField(name);
            return declared.get(object);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Constructs a class Instagram ships without a usable constructor. */
    private static Object allocate(String className) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return allocateInstance.invoke(unsafe, Class.forName(className));
    }
}
