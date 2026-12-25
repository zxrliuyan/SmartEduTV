package com.smartedu.smartedutv;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.Toast;

/**
 * Uses the official login page shown by basic.smartedu.cn. It is forced into
 * QR mode because a TV remote is a poor text-entry device: the user scans the
 * QR code with the official 智慧中小学 app on a phone and confirms there.
 *
 * The page's own SDK completes login (ticket -> cookies -> redirect). This app
 * only observes that the main frame left the auth host. Login credentials never
 * enter this app's native code.
 */
public class LoginActivity extends Activity {
    private static final String QR_TOGGLE_JS = ""
            + "(function(){"
            + "try{"
            + "var box=document.querySelector('.flx_v_codebox');"
            + "if(box){var im=box.querySelector('img');"
            + "if(!(im&&im.className&&im.className.indexOf('on')>=0)){box.click();}}"
            + "var st=document.getElementById('smartedu-qr-style');"
            + "if(!st){st=document.createElement('style');st.id='smartedu-qr-style';"
            + "st.innerHTML='#loginQRCode canvas{width:270px!important;height:270px!important}'"
            + "+ '.flx_passw_log{margin-top:18px!important}';"
            + "(document.head||document.documentElement).appendChild(st);}"
            + "}catch(e){}"
            + "})();";

    private WebView web;
    private boolean finished;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_login);
        setTitle(R.string.login_activity_name);

        Button reload = findViewById(R.id.btn_reload);
        Button back = findViewById(R.id.btn_back);
        web = findViewById(R.id.web_login);

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        // QR login needs no interaction with the web page. Keeping the WebView
        // unfocusable lets the TV remote reach the toolbar buttons reliably.
        web.setFocusable(false);
        web.setBackgroundColor(Color.rgb(8, 17, 31));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (finished || url == null) return;
                Uri uri = Uri.parse(url);
                String host = uri.getHost();
                if (host == null) return;
                if ("auth.smartedu.cn".equals(host)) {
                    if (uri.getPath() != null && uri.getPath().contains("/uias/login")) {
                        view.evaluateJavascript(QR_TOGGLE_JS, null);
                    }
                    return;
                }
                // The official ticket-form redirect returns to the main portal.
                // At this point the auth cookies are already in CookieManager.
                if (host.endsWith("smartedu.cn")
                        && !host.startsWith("auth.")
                        && !host.startsWith("sso.")) {
                    finishWithSuccess();
                }
            }

            @Override
            public void onReceivedError(WebView view, int errorCode,
                                        String description, String failingUrl) {
                if (failingUrl != null && failingUrl.equals(view.getUrl())) {
                    Toast.makeText(LoginActivity.this,
                            "登录页加载失败，请检查网络后点刷新二维码",
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        reload.setOnClickListener(v -> {
            finished = false;
            if (web != null) web.loadUrl(Repo.LOGIN_URL);
        });
        back.setOnClickListener(v -> finish());
        web.loadUrl(Repo.LOGIN_URL);
    }

    private void finishWithSuccess() {
        if (finished) return;
        finished = true;
        CookieManager.getInstance().flush();
        setResult(RESULT_OK);
        finish();
    }

    @Override
    public void onBackPressed() {
        finish();
    }
}
