package com.smartedu.smartedutv;

import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import android.util.Base64;

/**
 * Native counterpart of the authenticated media API used by the platform's
 * web player.
 *
 *  - the SSO cookie (set by the official login page in LoginActivity) is
 *    exchanged for a UC access token at sso.basic.smartedu.cn;
 *  - media requests carry an X-ND-AUTH HMAC-SHA256 header (and the playlist URL
 *    also carries accessToken=...);
 *  - the AES-128 HLS key is retrieved from ndvideo-key.ykt.eduyun.cn's
 *    two-step /signs + encrypted-key exchange.
 */
final class MediaGateway {
    static final String SDP_APP_ID = "e5649925-441d-4a53-b525-51a2f1c4e0a8";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 6.0.1; MiTV3S) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 SmartEduTV/1.0";
    private static final String REFERER = "https://basic.smartedu.cn/";
    private static final char[] NONCE_CHARS =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
    private static final Random RANDOM = new Random();

    private MediaGateway() {}

    static final class AuthException extends Exception {
        AuthException(String message) { super(message); }
    }

    static final class Token {
        final String accessToken;
        final String macKey;

        Token(String accessToken, String macKey) {
            this.accessToken = accessToken;
            this.macKey = macKey;
        }
    }

    static final class Response {
        final int code;
        final String contentType;
        final byte[] body;

        Response(int code, String contentType, byte[] body) {
            this.code = code;
            this.contentType = contentType;
            this.body = body;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Plain authenticated HTTP GET used for token exchange, metadata and media. */
    static Response request(String address, String method, Map<String, String> extraHeaders)
            throws IOException {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(address);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(45000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestMethod(method);
            connection.setRequestProperty("User-Agent", UA);
            connection.setRequestProperty("Accept", "*/*");
            connection.setRequestProperty("Referer", REFERER);
            connection.setRequestProperty("SDP-APP-ID", SDP_APP_ID);
            String cookie = CookieManager.getInstance().getCookie(address);
            if (cookie != null && !cookie.isEmpty()) {
                connection.setRequestProperty("Cookie", cookie);
            }
            if (extraHeaders != null) {
                for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                    connection.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 400
                    ? connection.getInputStream() : connection.getErrorStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (stream != null) {
                try (InputStream in = stream) {
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
                }
            }
            String type = connection.getContentType();
            return new Response(code, type == null ? "" : type, out.toByteArray());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static Response get(String address) throws IOException {
        return request(address, "GET", null);
    }

    /** Exchange the HttpOnly SSO cookie left by LoginActivity for a UC token. */
    static Token fetchToken() throws Exception {
        Response response = get("https://sso.basic.smartedu.cn/v1.1/sso/tokens");
        if (response.code == 401 || response.code == 403) {
            throw new AuthException("登录状态已过期，请返回重新扫码登录（SSO " + response.code + "）");
        }
        if (response.code != 200) {
            throw new IOException("SSO 换取登录令牌失败：HTTP " + response.code);
        }
        JSONObject json = new JSONObject(response.text());
        String access = json.optString("access_token", "");
        String mac = json.optString("mac_key", "");
        if (access.isEmpty() || mac.isEmpty()) {
            throw new AuthException("没有拿到登录令牌，请返回重新扫码登录");
        }
        return new Token(access, mac);
    }

    private static String mixed(int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            out.append(NONCE_CHARS[RANDOM.nextInt(NONCE_CHARS.length)]);
        }
        return out.toString();
    }

    /**
     * The platform's UC SDK signs:
     *   nonce + "\n" + METHOD + "\n" + path-and-query + "\n" + host + "\n"
     * with HMAC-SHA256(mac_key), Base64.
     */
    static String ndAuth(Token token, String address, String method) throws Exception {
        URI uri = URI.create(address);
        String relative = uri.getRawPath() == null ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) relative += "?" + uri.getRawQuery();
        String host = uri.getHost();
        if (uri.getPort() != -1 && uri.getPort() != 443) host += ":" + uri.getPort();
        String nonce = System.currentTimeMillis() + ":" + mixed(8);
        String toSign = nonce + "\n" + method.toUpperCase(Locale.US) + "\n"
                + relative + "\n" + host + "\n";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(token.macKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.encodeToString(
                mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        return "MAC id=\"" + token.accessToken + "\",nonce=\"" + nonce
                + "\",mac=\"" + signature + "\"";
    }

    static Response authGet(Token token, String address) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-ND-AUTH", ndAuth(token, address, "GET"));
        return request(address, "GET", headers);
    }

    /**
     * Read the lesson-package detail and choose the highest quality HLS stream
     * from the first micro_lesson_video relation.
     */
    static String resolveHlsUrl(String activityId) throws Exception {
        String[] hosts = {
                "https://s-file-2.ykt.cbern.com.cn",
                "https://s-file-1.ykt.cbern.com.cn"
        };
        Response detailResponse = null;
        for (String host : hosts) {
            String url = host + "/zxx/ndrv2/national_lesson/resources/details/"
                    + activityId + ".json";
            Response candidate = get(url);
            if (candidate.code == 200) {
                detailResponse = candidate;
                break;
            }
            detailResponse = candidate;
        }
        if (detailResponse == null || detailResponse.code != 200) {
            throw new IOException("读取课程详情失败："
                    + (detailResponse == null ? "无响应" : "HTTP " + detailResponse.code));
        }
        JSONObject detail = new JSONObject(detailResponse.text());
        JSONObject relations = detail.optJSONObject("relations");
        if (relations == null) throw new IOException("课程详情里没有资源关系");
        JSONArray items = relations.optJSONArray("national_course_resource");
        if (items == null) throw new IOException("课程详情里没有国家课资源");

        String bestUrl = null;
        int bestScore = -1;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            if (!"micro_lesson_video".equals(item.optString("resource_type_code", ""))) continue;
            JSONArray tiItems = item.optJSONArray("ti_items");
            if (tiItems == null) continue;
            for (int j = 0; j < tiItems.length(); j++) {
                JSONObject ti = tiItems.optJSONObject(j);
                if (ti == null || !"m3u8".equals(ti.optString("ti_format", ""))) continue;
                JSONArray storages = ti.optJSONArray("ti_storages");
                if (storages == null) continue;
                for (int k = 0; k < storages.length(); k++) {
                    String url = storages.optString(k, "");
                    if (url.isEmpty()) continue;
                    int score = qualityScore(url);
                    if (score > bestScore) {
                        bestScore = score;
                        bestUrl = url;
                    }
                }
            }
        }
        if (bestUrl == null) throw new IOException("这个课程没有可播放的视频流");
        return bestUrl;
    }

    private static int qualityScore(String url) {
        if (url.contains("1920x1080")) return 5;
        if (url.contains("1280x720")) return 4;
        if (url.contains("852x480")) return 3;
        if (url.contains("640x360")) return 2;
        return 1;
    }

    static String md5Hex(String value) throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        byte[] digest = md5.digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 0xff));
        return hex.toString();
    }
}
