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
 * Search: Instagram asks its own backend for GIFs and parses the answer into Giphy models. The
 * provider's response mapper is hooked, so this searches Klipy, writes the results in the Giphy
 * response shape and lets Instagram parse them with its own parser, exactly as if Giphy had
 * answered. Any failure leaves the original results in place.
 *
 * Send: Instagram sends a picked GIF by its Giphy id and lets its server fetch the media, which no
 * Klipy id can satisfy. Instead the picked GIF's bytes are downloaded and handed to the composer's
 * paste path as if the keyboard had committed them, which uploads them as animated media (the route
 * the "Send keyboard GIFs" patch uses).
 *
 * Names Instagram obfuscates change between builds, so the patch hands them over through
 * {@link #configure(String)} instead of writing them down here.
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

    // Names from the build being patched, set through configure().
    private static volatile String readerFactoryClass;
    private static volatile String readerFactoryMethod;
    private static volatile String parserClassName;
    private static volatile String parserInstanceField;
    private static volatile String pasteWrapperClass;
    private static volatile String pasteContentClass;

    /** Giphy image variants Instagram's parser reads, filled from one Klipy tier each. */
    private static final String[] VARIANTS = {
            "fixed_height", "downsampled", "fixed_height_downsampled", "downsized",
            "original", "fixed_height_still"
    };

    private KlipyGif() {
    }

    /**
     * Injection point, at every provider response mapper. Carries the class names that differ
     * between Instagram builds.
     *
     * @param config Semicolon separated class names, see the patch that builds this string.
     */
    public static void configure(String config) {
        if (config == null) return;
        String[] parts = config.split("\\|", -1);
        if (parts.length < 6) return;
        readerFactoryClass = binaryName(parts[0]);
        readerFactoryMethod = emptyToNull(parts[1]);
        parserClassName = binaryName(parts[2]);
        parserInstanceField = emptyToNull(parts[3]);
        pasteContentClass = binaryName(parts[4]);
        pasteWrapperClass = binaryName(parts[5]);
    }

    /** A dex type descriptor (LX/0abc;) as the name Class.forName wants (X.0abc). */
    private static String binaryName(String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) return null;
        String name = descriptor;
        if (name.startsWith("L") && name.endsWith(";")) {
            name = name.substring(1, name.length() - 1);
        }
        return name.replace('/', '.');
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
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
        String factoryClass = readerFactoryClass;
        String factoryMethod = readerFactoryMethod;
        String parserClass = parserClassName;
        String parserField = parserInstanceField;
        if (factoryClass == null || factoryMethod == null || parserClass == null || parserField == null) {
            throw new IOException("The Klipy patch did not learn this build's parser classes");
        }

        Object reader = Class.forName(factoryClass)
                .getMethod(factoryMethod, String.class)
                .invoke(null, json);

        Class<?> parser = Class.forName(parserClass);
        Object instance = parser.getField(parserField).get(null);
        Object parsed = null;
        for (Method method : parser.getMethods()) {
            if (!method.getName().equals("parseFromJsonParser")) continue;
            if (method.getParameterCount() != 1) continue;
            if (!method.getParameterTypes()[0].isInstance(reader)) continue;
            parsed = method.invoke(instance, reader);
            break;
        }
        if (parsed == null) throw new IOException("No Giphy response parser method");

        List<?> list = null;
        for (Field field : parsed.getClass().getFields()) {
            if (!List.class.isAssignableFrom(field.getType())) continue;
            Object value = field.get(parsed);
            if (value instanceof List) {
                list = (List<?>) value;
                break;
            }
        }
        if (list == null) throw new IOException("Instagram parsed no Klipy items");
        return new ArrayList<>(list);
    }

    /** Hands the parsed items to the provider response Instagram is about to map. */
    private static void apply(Object response, List<Object> items) throws Exception {
        Class<?> type = response.getClass();

        // The Meta response holds a nested model of per-source lists; the direct one a single list.
        Field boxField = null;
        for (Field field : type.getFields()) {
            if (field.getType().isPrimitive() || field.getType() == String.class) continue;
            if (List.class.isAssignableFrom(field.getType())) continue;
            if (!hasListField(field.getType())) continue;
            boxField = field;
            break;
        }

        if (boxField != null) {
            Object box = boxField.get(response);
            Class<?> boxType = boxField.getType();
            if (box == null) {
                java.lang.reflect.Constructor<?> constructor = boxType.getDeclaredConstructor();
                constructor.setAccessible(true);
                box = constructor.newInstance();
                boxField.set(response, box);
            }
            Field target = gifListField(box, boxType);
            if (target == null) throw new IOException("No GIF list in the provider response");
            target.set(box, items);
            return;
        }

        for (Field field : type.getFields()) {
            if (List.class.isAssignableFrom(field.getType())) {
                field.set(response, items);
                return;
            }
        }
        throw new IOException("No list in the provider response");
    }

    /**
     * The list field a GIF source is read from. Instagram fills every list, so the one that carried
     * the Giphy items is the GIF list; when Giphy returned nothing the first list is used.
     */
    /**
     * The list field a GIF source is read from. Instagram fills every list, so the one that carried
     * the Giphy items is the GIF list; when Giphy returned nothing the first list is used.
     */
    private static boolean hasListField(Class<?> type) {
        for (Field field : type.getFields()) {
            if (List.class.isAssignableFrom(field.getType())) return true;
        }
        return false;
    }

    private static Field gifListField(Object box, Class<?> boxType) throws Exception {
        Field first = null;
        for (Field field : boxType.getFields()) {
            if (!List.class.isAssignableFrom(field.getType())) continue;
            if (first == null) first = field;
            Object value = field.get(box);
            if (value instanceof List && !((List<?>) value).isEmpty()) return field;
        }
        return first;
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
     * The action carries the GIF Instagram would send by its Giphy id; that id is one this session
     * served, so it is looked up rather than read from a field whose name differs per build.
     */
    private static String klipyUrlOf(Object actions) {
        return findInGif(actions, 0);
    }

    private static String findInGif(Object value, int depth) {
        if (value == null || depth > 4) return null;
        Class<?> type = value.getClass();
        String name = type.getName();

        if (name.endsWith("DirectAnimatedMedia")) {
            for (Field field : type.getFields()) {
                if (field.getType() != String.class) continue;
                Object raw = null;
                try {
                    raw = field.get(value);
                } catch (Throwable ignored) {
                    continue;
                }
                if (!(raw instanceof String)) continue;
                String url;
                synchronized (SERVED) {
                    url = SERVED.get(raw);
                }
                if (url != null) return url;
            }
        }

        if (value instanceof Iterable) {
            for (Object entry : (Iterable<?>) value) {
                String hit = findInGif(entry, depth + 1);
                if (hit != null) return hit;
            }
            return null;
        }
        if (!name.startsWith("com.instagram")) return null;

        for (Field field : type.getFields()) {
            if (field.getType().isPrimitive()) continue;
            try {
                String hit = findInGif(field.get(value), depth + 1);
                if (hit != null) return hit;
            } catch (Throwable ignored) {
                // Field not readable, keep looking.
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
        String contentClass = pasteContentClass;
        String wrapperClass = pasteWrapperClass;
        if (contentClass == null || wrapperClass == null) {
            Logger.printInfo(() -> "The Klipy patch did not learn this build's paste classes");
            return;
        }

        InputContentInfo info = new InputContentInfo(
                uri, new ClipDescription("gif", new String[]{"image/gif"}), null);
        Object content = allocate(contentClass);
        setSingleField(content, info);
        Object wrapper = allocate(wrapperClass);
        setSingleField(wrapper, content);

        for (Method method : listener.getClass().getMethods()) {
            if (method.getParameterCount() != 1) continue;
            if (method.getReturnType() != boolean.class) continue;
            if (!method.getParameterTypes()[0].isInstance(wrapper)) continue;
            method.invoke(listener, wrapper);
            return;
        }
        Logger.printInfo(() -> "The composer's paste listener has no content method");
    }

    /** Both wrapper classes hold one field; its name is obfuscated per build. */
    private static void setSingleField(Object target, Object value) throws Exception {
        for (Field field : target.getClass().getFields()) {
            if (field.getType().isInstance(value)) {
                field.set(target, value);
                return;
            }
        }
        throw new IOException("No field for the paste content");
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
