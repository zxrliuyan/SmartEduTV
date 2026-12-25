package com.smartedu.smartedutv;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Loopback-only HLS bridge for the TV's API-23 MediaPlayer.
 *
 * The portal's streams need per-request X-ND-AUTH signatures and use AES-128
 * HLS encryption. Android 6's MediaPlayer cannot add dynamic HTTP headers or
 * call the portal's key-signing API, so this tiny local server sits between
 * VideoView and the upstream CDN:
 *
 *   VideoView -> 127.0.0.1/playlist.m3u8 -> upstream signed playlist -> rewritten
 *   VideoView -> 127.0.0.1/seg/N.ts -> signed upstream fetch + AES decrypt -> clear TS
 */
final class HlsProxyServer {
    private static final String TAG = "SmartEduTV/Hls";

    private final MediaGateway.Token token;
    private final List<String> segmentUrls;
    private final byte[] hlsKey;
    private final byte[] explicitIv;
    private final long mediaSequence;
    private final String playlistBody;
    private final ServerSocket serverSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final Thread acceptThread;
    private final int port;

    private HlsProxyServer(MediaGateway.Token token, List<String> segmentUrls,
                           byte[] hlsKey, byte[] explicitIv, long mediaSequence,
                           List<String> templateLines) throws IOException {
        this.token = token;
        this.segmentUrls = segmentUrls;
        this.hlsKey = hlsKey;
        this.explicitIv = explicitIv;
        this.mediaSequence = mediaSequence;
        this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        this.port = serverSocket.getLocalPort();
        StringBuilder body = new StringBuilder();
        for (String line : templateLines) {
            body.append(line).append('\n');
        }
        String rendered = body.toString();
        for (int i = 0; i < segmentUrls.size(); i++) {
            rendered = rendered.replace("__DSH_SEG_" + i + "__",
                    "http://127.0.0.1:" + port + "/seg/" + i + ".ts");
        }
        this.playlistBody = rendered;
        this.acceptThread = new Thread(this::acceptLoop, "SmartEduTV-HlsAccept");
        this.acceptThread.start();
    }

    static HlsProxyServer open(String activityId) throws Exception {
        MediaGateway.Token token = MediaGateway.fetchToken();
        String streamUrl = MediaGateway.resolveHlsUrl(activityId);
        String authedUrl = appendAccessToken(streamUrl, token.accessToken);
        MediaGateway.Response response = MediaGateway.authGet(token, authedUrl);
        if (response.code == 401 || response.code == 403) {
            throw new MediaGateway.AuthException("视频授权失败（HTTP " + response.code
                    + "），请返回重新扫码登录");
        }
        if (response.code != 200) {
            throw new IOException("获取播放列表失败：HTTP " + response.code);
        }
        String playlist = response.text();
        String playlistUrl = authedUrl;

        // Normally the chosen variant URL is already a media playlist. For a
        // master playlist, follow its first variant once (and sign it directly).
        for (int depth = 0; depth < 3 && playlist.contains("#EXT-X-STREAM-INF"); depth++) {
            String variant = firstUriLine(playlist);
            if (variant == null) throw new IOException("主播放列表里没有可用的清晰度");
            String nextUrl = new URL(new URL(playlistUrl), variant).toString();
            if (!nextUrl.contains("accessToken=")) {
                nextUrl = appendAccessToken(nextUrl, token.accessToken);
            }
            MediaGateway.Response next = MediaGateway.authGet(token, nextUrl);
            if (next.code != 200) throw new IOException("获取清晰度播放列表失败：HTTP " + next.code);
            playlistUrl = nextUrl;
            playlist = next.text();
        }
        if (!playlist.contains("#EXTINF")) throw new IOException("播放列表里没有视频分片");

        List<String> originalLines = new ArrayList<>();
        String[] rawLines = playlist.replace("\r", "").split("\n");
        for (String line : rawLines) originalLines.add(line.trim());

        long mediaSequence = parseMediaSequence(originalLines);
        String keyMethod = null;
        String keyUri = null;
        String ivText = null;
        for (String line : originalLines) {
            if (!line.startsWith("#EXT-X-KEY")) continue;
            String method = attribute(line, "METHOD");
            String uri = attribute(line, "URI");
            if (method != null) keyMethod = method;
            if (uri != null) keyUri = uri;
            ivText = attribute(line, "IV");
        }
        byte[] key = null;
        byte[] explicitIv = null;
        if (keyMethod != null && !"NONE".equalsIgnoreCase(keyMethod)) {
            if (!"AES-128".equalsIgnoreCase(keyMethod) || keyUri == null) {
                throw new IOException("不支持的加密方式：" + keyMethod);
            }
            key = fetchKey(token, keyUri);
            if (ivText != null) explicitIv = parseIv(ivText);
        }

        List<String> segmentUrls = new ArrayList<>();
        List<String> template = new ArrayList<>();
        for (String line : originalLines) {
            if (line.startsWith("#EXT-X-KEY")) continue;  // decryption happens in the bridge
            if (line.startsWith("#EXT-X-BYTERANGE") || line.startsWith("#EXT-X-MAP")) {
                throw new IOException("暂不支持该播放列表的 BYTERANGE/MAP 格式");
            }
            if (!line.isEmpty() && !line.startsWith("#")) {
                String absolute = new URL(new URL(playlistUrl), line).toString();
                int index = segmentUrls.size();
                segmentUrls.add(absolute);
                template.add("__DSH_SEG_" + index + "__");
            } else {
                template.add(line);
            }
        }
        if (segmentUrls.isEmpty()) throw new IOException("没有找到视频分片地址");
        Log.i(TAG, "proxy ready: segments=" + segmentUrls.size()
                + " encrypted=" + (key != null) + " mediaSequence=" + mediaSequence);
        return new HlsProxyServer(token, segmentUrls, key, explicitIv, mediaSequence, template);
    }

    int getPort() { return port; }

    String getPlaylistUrl() {
        return "http://127.0.0.1:" + port + "/playlist.m3u8";
    }

    private static String appendAccessToken(String url, String accessToken) throws Exception {
        return url + (url.contains("?") ? "&" : "?") + "accessToken="
                + URLEncoder.encode(accessToken, "UTF-8");
    }

    private static String firstUriLine(String playlist) {
        for (String raw : playlist.split("\n")) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) return line;
        }
        return null;
    }

    private static long parseMediaSequence(List<String> lines) {
        for (String line : lines) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    return Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
                } catch (NumberFormatException ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }

    /** Parse an HLS attribute list like METHOD=AES-128,URI="https://...",IV=0x00.. */
    private static String attribute(String line, String key) {
        String marker = key + "=";
        int start = line.indexOf(marker);
        if (start < 0) return null;
        int pos = start + marker.length();
        if (pos >= line.length()) return null;
        if (line.charAt(pos) == '"') {
            int end = line.indexOf('"', pos + 1);
            return end < 0 ? null : line.substring(pos + 1, end);
        }
        int end = line.indexOf(',', pos);
        return (end < 0 ? line.substring(pos) : line.substring(pos, end)).trim();
    }

    private static byte[] parseIv(String text) throws Exception {
        String hex = text.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
        if (hex.length() % 2 != 0) hex = "0" + hex;
        if (hex.length() > 32) throw new IOException("IV 长度不正确");
        byte[] out = new byte[16];
        int offset = 16 - hex.length() / 2;
        for (int i = 0; i < hex.length(); i += 2) {
            out[offset + i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return out;
    }

    private static byte[] fetchKey(MediaGateway.Token token, String keyUri) throws Exception {
        String signsUrl = keyUri + "/signs";
        MediaGateway.Response signsResponse = MediaGateway.authGet(token, signsUrl);
        if (signsResponse.code != 200) {
            throw new IOException("获取密钥签名失败：HTTP " + signsResponse.code);
        }
        String nonce = new JSONObject(signsResponse.text()).optString("nonce", "");
        if (nonce.isEmpty()) throw new IOException("密钥签名接口没有返回 nonce");

        String keyId = keyUri;
        int slash = keyId.lastIndexOf('/');
        if (slash >= 0) keyId = keyId.substring(slash + 1);
        int question = keyId.indexOf('?');
        if (question >= 0) keyId = keyId.substring(0, question);

        MessageDigest md5 = MessageDigest.getInstance("MD5");
        byte[] digest = md5.digest((nonce + keyId).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 0xff));
        String sign = hex.substring(0, 16);

        String keyUrl = keyUri + (keyUri.contains("?") ? "&" : "?") + "nonce="
                + URLEncoder.encode(nonce, "UTF-8") + "&sign=" + sign;
        MediaGateway.Response keyResponse = MediaGateway.authGet(token, keyUrl);
        if (keyResponse.code != 200) {
            throw new IOException("获取加密密钥失败：HTTP " + keyResponse.code);
        }
        JSONObject keyJson = new JSONObject(keyResponse.text());
        byte[] encrypted = Base64.decode(keyJson.optString("key", ""), Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(sign.getBytes(StandardCharsets.US_ASCII), "AES"));
        byte[] key = cipher.doFinal(encrypted);
        if (key.length != 16) throw new IOException("解密后的 HLS 密钥长度异常：" + key.length);
        return key;
    }

    private void acceptLoop() {
        while (!stopped.get()) {
            try {
                final Socket socket = serverSocket.accept();
                pool.execute(() -> handle(socket));
            } catch (IOException e) {
                if (!stopped.get()) Log.w(TAG, "accept failed", e);
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            String header;
            while ((header = reader.readLine()) != null && !header.isEmpty()) {
                // Consume request headers. Range is ignored: MediaPlayer uses full segments.
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeStatus(s.getOutputStream(), 400, "Bad Request", "text/plain", new byte[0]);
                return;
            }
            String method = parts[0];
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            if ("/playlist.m3u8".equals(path)) {
                byte[] body = playlistBody.getBytes(StandardCharsets.UTF_8);
                writeStatus(s.getOutputStream(), 200, "OK", "application/vnd.apple.mpegurl",
                        "HEAD".equals(method) ? new byte[0] : body);
            } else if (path.startsWith("/seg/") && path.endsWith(".ts")) {
                int index;
                try {
                    index = Integer.parseInt(path.substring(5, path.length() - 3));
                } catch (NumberFormatException e) {
                    index = -1;
                }
                if (index < 0 || index >= segmentUrls.size()) {
                    writeStatus(s.getOutputStream(), 404, "Not Found", "text/plain", new byte[0]);
                    return;
                }
                byte[] body = getSegment(index);
                writeStatus(s.getOutputStream(), 200, "OK", "video/mp2t",
                        "HEAD".equals(method) ? new byte[0] : body);
            } else {
                writeStatus(s.getOutputStream(), 404, "Not Found", "text/plain", new byte[0]);
            }
        } catch (Exception e) {
            Log.e(TAG, "proxy request failed", e);
        }
    }

    private byte[] getSegment(int index) throws Exception {
        String url = segmentUrls.get(index);
        MediaGateway.Response response = MediaGateway.authGet(token, url);
        if (response.code != 200) {
            // One retry helps on transient Wi-Fi hiccups while streaming.
            Thread.sleep(250);
            response = MediaGateway.authGet(token, url);
        }
        if (response.code != 200) throw new IOException("分片 HTTP " + response.code);
        if (hlsKey == null) return response.body;
        byte[] iv = explicitIv != null ? explicitIv : sequenceIv(mediaSequence + index);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(hlsKey, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(response.body);
    }

    private static byte[] sequenceIv(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (sequence & 0xff);
            sequence >>= 8;
        }
        return iv;
    }

    private static void writeStatus(OutputStream output, int code, String reason,
                                    String type, byte[] body) throws IOException {
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) output.write(body);
        output.flush();
    }

    void close() {
        if (!stopped.compareAndSet(false, true)) return;
        try { serverSocket.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }
}
