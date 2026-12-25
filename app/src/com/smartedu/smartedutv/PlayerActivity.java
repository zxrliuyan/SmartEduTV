package com.smartedu.smartedutv;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native HLS playback on Android 6.
 *
 * The site's web player requires ES2018+ JavaScript, which the TV's bundled
 * WebView 56 cannot parse. Instead the app talks to the same authenticated
 * media endpoints directly: SSO token -> signed m3u8 -> signed AES-128 key and
 * segments. HlsProxyServer bridges the signed, encrypted HLS to a clear,
 * loopback-only playlist that the TV's MediaPlayer (VideoView) can play.
 */
public class PlayerActivity extends Activity {
    private static final String TAG = "SmartEduTV/Player";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_TITLE = "title";
    public static final int RESULT_LOGIN_REQUIRED = 2001;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private VideoView videoView;
    private ProgressBar progress;
    private TextView errorView;
    private TextView titleView;
    private TextView hintView;
    private static final long OVERLAY_TIMEOUT_MS = 5000L;
    private boolean destroyed;
    private final Runnable hideOverlays = () -> {
        if (destroyed) return;
        if (titleView != null) titleView.setVisibility(View.GONE);
        if (hintView != null) hintView.setVisibility(View.GONE);
    };
    private HlsProxyServer proxy;
    private boolean prepared;
    private boolean wasPlayingWhenPaused;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);
        setTitle(R.string.player_activity_name);

        videoView = findViewById(R.id.player_video);
        progress = findViewById(R.id.player_progress);
        errorView = findViewById(R.id.player_error);
        hintView = findViewById(R.id.player_hint);
        titleView = findViewById(R.id.player_title);

        String title = getIntent().getStringExtra(EXTRA_TITLE);
        titleView.setText(title == null || title.isEmpty() ? "课程视频" : title);
        String pageUrl = getIntent().getStringExtra(EXTRA_URL);
        String activityId = null;
        if (pageUrl != null) {
            try {
                activityId = Uri.parse(pageUrl).getQueryParameter("activityId");
            } catch (Exception ignored) {
            }
        }
        if (activityId == null || activityId.isEmpty()) {
            showError("缺少课程编号，无法播放");
            return;
        }

        videoView.setOnPreparedListener(mp -> {
            prepared = true;
            progress.setVisibility(View.GONE);
            errorView.setVisibility(View.GONE);
            mp.setLooping(false);
            videoView.start();
            showOverlays("正在播放 · OK 暂停/继续 · 左右键快退/快进 · 返回键退出");
        });
        videoView.setOnCompletionListener(mp -> {
            showOverlays("播放完毕 · 返回键退出");
        });
        videoView.setOnErrorListener((mp, what, extra) -> {
            Log.e(TAG, "VideoView error what=" + what + " extra=" + extra);
            showError("视频播放失败（" + what + "/" + extra + "）\n请按返回键重试");
            return true;
        });

        final String requestedActivity = activityId;
        progress.setVisibility(View.VISIBLE);
        showOverlays("正在获取播放授权并准备视频…");
        executor.execute(() -> {
            try {
                final HlsProxyServer opened = HlsProxyServer.open(requestedActivity);
                ui.post(() -> startLocalPlayback(opened));
            } catch (MediaGateway.AuthException e) {
                ui.post(() -> {
                    if (destroyed) return;
                    Log.w(TAG, "auth error", e);
                    Toast.makeText(this, "登录状态失效，请重新扫码登录", Toast.LENGTH_LONG).show();
                    setResult(RESULT_LOGIN_REQUIRED);
                    finish();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (destroyed) return;
                    Log.e(TAG, "prepare playback failed", e);
                    showError("获取播放地址失败：" + readable(e));
                });
            }
        });
    }

    private void startLocalPlayback(HlsProxyServer opened) {
        if (destroyed || isFinishing()) {
            opened.close();
            return;
        }
        proxy = opened;
        Log.i(TAG, "VideoView playlist=" + opened.getPlaylistUrl());
        videoView.setVideoURI(Uri.parse(opened.getPlaylistUrl()));
        // VideoView will prepare and start in the listener registered above.
    }

    private void showError(String message) {
        progress.setVisibility(View.GONE);
        errorView.setText(message);
        errorView.setVisibility(View.VISIBLE);
        showOverlays("返回键退出");
    }

    private void showOverlays(String hint) {
        if (destroyed) return;
        titleView.setVisibility(View.VISIBLE);
        hintView.setVisibility(View.VISIBLE);
        hintView.setText(hint);
        ui.removeCallbacks(hideOverlays);
        ui.postDelayed(hideOverlays, OVERLAY_TIMEOUT_MS);
    }

    private static String readable(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean playbackKey = code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || code == KeyEvent.KEYCODE_DPAD_LEFT
                || code == KeyEvent.KEYCODE_DPAD_RIGHT;
        if (!playbackKey) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) return true;
        if (event.getAction() != KeyEvent.ACTION_UP) return true;
        if (code == KeyEvent.KEYCODE_DPAD_LEFT && prepared) {
            int target = Math.max(0, videoView.getCurrentPosition() - 10000);
            videoView.seekTo(target);
            Toast.makeText(this, "快退 10 秒", Toast.LENGTH_SHORT).show();
        } else if (code == KeyEvent.KEYCODE_DPAD_RIGHT && prepared) {
            int duration = videoView.getDuration();
            int target = videoView.getCurrentPosition() + 10000;
            if (duration > 0) target = Math.min(duration, target);
            videoView.seekTo(target);
            Toast.makeText(this, "快进 10 秒", Toast.LENGTH_SHORT).show();
        } else if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER) {
            if (prepared) {
                if (videoView.isPlaying()) {
                    videoView.pause();
                    showOverlays("已暂停 · OK 继续 · 返回键退出");
                } else {
                    videoView.start();
                    showOverlays("正在播放 · OK 暂停/继续 · 左右键快退/快进 · 返回键退出");
                }
            }
        }
        return true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        wasPlayingWhenPaused = videoView != null && videoView.isPlaying();
        if (wasPlayingWhenPaused) videoView.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (wasPlayingWhenPaused && prepared && videoView != null) {
            videoView.start();
            wasPlayingWhenPaused = false;
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        if (videoView != null) {
            try {
                videoView.stopPlayback();
            } catch (Exception ignored) {
            }
        }
        if (proxy != null) {
            proxy.close();
            proxy = null;
        }
        super.onDestroy();
    }
}
