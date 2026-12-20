package xyz.orachen.health.panel.xposed;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.json.JSONObject;

/** Decodes UMS card strategy push payloads without retaining or logging their display text. */
final class UmsPushDecoder {
    private static final int MAX_BYTES = 65_536;

    static final class Data {
        final int cardId;
        final String cardName;
        final String layoutName;
        final String json;

        Data(int cardId, String cardName, String layoutName, String json) {
            this.cardId = cardId;
            this.cardName = cardName == null ? "" : cardName;
            this.layoutName = layoutName == null ? "" : layoutName;
            this.json = json == null ? "" : json;
        }
    }

    private final Method clientParser;
    private final Method uiParser;

    UmsPushDecoder(ClassLoader loader) {
        clientParser = resolveParser(
                loader,
                "com.oplus.pantanal.ums.cardservice.valueobject.model.UIDataClientProto");
        uiParser = resolveParser(
                loader,
                "com.oplus.pantanal.ums.cardservice.valueobject.model.UIDataProto");
    }

    Data decode(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) return null;
        Data decoded = decodeProto(clientParser, raw);
        if (decoded == null) decoded = decodeProto(uiParser, raw);
        if (decoded == null) decoded = decodeBytes(raw, -1, "", "");
        return decoded;
    }

    private static Method resolveParser(ClassLoader loader, String className) {
        try {
            Class<?> type = Class.forName(className, false, loader);
            return type.getMethod("parseFrom", byte[].class);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static Data decodeProto(Method parser, byte[] raw) {
        if (parser == null) return null;
        try {
            Object proto = parser.invoke(null, (Object) raw);
            if (proto == null) return null;
            int cardId = intValue(invoke(proto, "getCardId"), -1);
            String name = stringValue(invoke(proto, "getName"));
            String layout = stringValue(invoke(proto, "getLayoutName"));
            String compression = enumName(invoke(proto, "getCompress"));
            Object data = invoke(proto, "getData");
            Data decoded = null;
            if (data instanceof String) {
                decoded = decodeText((String) data, compression, cardId, name, layout);
            } else if (data != null) {
                byte[] bytes = byteArray(data);
                if (bytes != null && bytes.length > 0) {
                    decoded = decodeBytes(bytes, cardId, name, layout);
                }
            }
            if (decoded != null) return decoded;
            byte[] alternative = byteArray(invoke(proto, "getValue"));
            return alternative == null
                    ? null
                    : decodeBytes(alternative, cardId, name, layout);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Data decodeText(
            String raw, String compression, int cardId, String name, String layout) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty() || text.length() > MAX_BYTES) return null;
        if ("FLATER".equals(compression)) {
            byte[] inflated = inflateBase64(text);
            return inflated == null ? null : decodeBytes(inflated, cardId, name, layout);
        }
        if (!looksLikeJson(text)) {
            byte[] inflated = inflateBase64(text);
            if (inflated != null) return decodeBytes(inflated, cardId, name, layout);
            return null;
        }
        try {
            JSONObject envelope = new JSONObject(text);
            if ("1".equals(String.valueOf(envelope.opt("compress")))
                    && envelope.opt("data") instanceof String) {
                byte[] inflated = inflateBase64(envelope.optString("data"));
                if (inflated == null) return null;
                String nextLayout = layout.isEmpty()
                        ? envelope.optString("layoutName")
                        : layout;
                String nextName = name.isEmpty() ? envelope.optString("name") : name;
                return decodeBytes(inflated, cardId, nextName, nextLayout);
            }
        } catch (Throwable ignored) {
            return null;
        }
        return new Data(cardId, name, layout, text);
    }

    private static Data decodeBytes(byte[] raw, int cardId, String name, String layout) {
        if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) return null;
        byte[] decoded = inflateIfNeeded(raw);
        if (decoded == null || decoded.length == 0 || decoded.length > MAX_BYTES) return null;
        String text = new String(decoded, StandardCharsets.UTF_8).trim();
        if (!looksLikeJson(text) || text.length() > MAX_BYTES) return null;
        try {
            if (text.charAt(0) == '{') new JSONObject(text);
        } catch (Throwable invalid) {
            return null;
        }
        return new Data(cardId, name, layout, text);
    }

    private static byte[] inflateBase64(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_BYTES) return null;
        try {
            String compact = text.replace("\r", "").replace("\n", "");
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(compact);
            } catch (IllegalArgumentException standardFailed) {
                decoded = Base64.getUrlDecoder().decode(compact);
            }
            return inflateIfNeeded(decoded);
        } catch (Throwable invalid) {
            return null;
        }
    }

    private static byte[] inflateIfNeeded(byte[] raw) {
        if (raw == null || raw.length < 2) return raw;
        boolean gzip = raw[0] == 0x1f && (raw[1] & 0xff) == 0x8b;
        boolean zlib = raw[0] == 0x78;
        if (!gzip && !zlib) return raw;
        try {
            InputStream stream = gzip
                    ? new GZIPInputStream(new ByteArrayInputStream(raw))
                    : new InflaterInputStream(new ByteArrayInputStream(raw));
            return readBounded(stream);
        } catch (IOException firstFailure) {
            if (!zlib) return null;
            try {
                return readBounded(new InflaterInputStream(
                        new ByteArrayInputStream(raw), new Inflater(true)));
            } catch (IOException invalid) {
                return null;
            }
        }
    }

    private static byte[] readBounded(InputStream stream) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count == 0) continue;
                if (output.size() + count > MAX_BYTES) return null;
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static Object invoke(Object target, String method) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] byteArray(Object value) {
        if (value instanceof byte[]) return (byte[]) value;
        Object bytes = invoke(value, "toByteArray");
        return bytes instanceof byte[] ? (byte[]) bytes : null;
    }

    private static String enumName(Object value) {
        return value instanceof Enum<?> ? ((Enum<?>) value).name() : "";
    }

    private static String stringValue(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static boolean looksLikeJson(String text) {
        return text != null && text.length() >= 2 &&
                ((text.startsWith("{") && text.endsWith("}")) ||
                        (text.startsWith("[") && text.endsWith("]")));
    }
}
