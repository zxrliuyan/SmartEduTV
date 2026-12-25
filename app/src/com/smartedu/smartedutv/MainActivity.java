package com.smartedu.smartedutv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * TV-friendly browser for the public "同步课堂 / 国家课" catalogue.
 *
 * Course metadata is loaded directly from the JSON APIs used by
 * basic.smartedu.cn. Authentication and DRM video playback use the platform's
 * own web pages inside WebView so the user's credentials never pass through
 * this app's native code.
 */
public class MainActivity extends Activity {
    private static final int REQ_LOGIN = 1001;
    private static final int REQ_PLAY = 1002;
    private static final String PREFS = "smartedu_tv";
    private static final String PREF_LOGGED_IN = "logged_in";
    private static final String PREF_PATH = "path_ids";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private TextView tvAccount;
    private TextView tvFilter;
    private TextView tvBook;
    private TextView tvStatus;
    private Button btnLogin;
    private Button btnPick;
    private Button btnRefresh;
    private Button btnUpdate;
    private ProgressBar progress;
    private ListView lessonList;

    private Repo.TagBook tagBook;
    private List<Repo.Material> materials;
    private List<Repo.TagNode> selected = new ArrayList<>();
    private Repo.Material material;
    private List<Repo.LessonGroup> lessonGroups = new ArrayList<>();
    private final List<DirectoryRow> directoryRows = new ArrayList<>();
    private DirectoryAdapter directoryAdapter;

    private boolean loading;
    private int loadGeneration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        tvAccount = findViewById(R.id.tv_account);
        tvFilter = findViewById(R.id.tv_filter);
        tvBook = findViewById(R.id.tv_book);
        tvStatus = findViewById(R.id.tv_status);
        btnLogin = findViewById(R.id.btn_login);
        btnPick = findViewById(R.id.btn_pick);
        btnRefresh = findViewById(R.id.btn_refresh);
        btnUpdate = findViewById(R.id.btn_update);
        progress = findViewById(R.id.progress);
        lessonList = findViewById(R.id.list_lessons);

        btnLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onLoginButton(); }
        });
        btnPick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onPickCourse(); }
        });
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { loadAll(true); }
        });
        btnUpdate.setOnClickListener(v -> UpdateManager.checkNow(MainActivity.this));
        lessonList.setOnItemClickListener((parent, view, position, id) ->
                onDirectoryItemClicked(position));

        updateLoginUi();
        loadAll(false);
        UpdateManager.checkOnStart(getApplicationContext());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prefs != null) updateLoginUi();
    }

    @Override
    protected void onDestroy() {
        loadGeneration++;
        ui.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private boolean loggedIn() {
        return prefs.getBoolean(PREF_LOGGED_IN, false);
    }

    private void updateLoginUi() {
        boolean logged = loggedIn();
        tvAccount.setVisibility(logged ? View.GONE : View.VISIBLE);
        tvAccount.setText(logged ? "" : "未登录");
        btnLogin.setText(logged ? "退出登录" : "扫码登录");
    }

    private void onLoginButton() {
        if (loggedIn()) {
            new AlertDialog.Builder(this)
                    .setTitle("退出登录")
                    .setMessage("清除本机保存的登录状态？")
                    .setPositiveButton("退出", (dialog, which) -> logout())
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            openLogin();
        }
    }

    private void openLogin() {
        startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN);
    }

    private void logout() {
        CookieManager.getInstance().removeAllCookies(null);
        CookieManager.getInstance().flush();
        prefs.edit().remove(PREF_LOGGED_IN).apply();
        updateLoginUi();
        Toast.makeText(this, "已退出登录", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_LOGIN) {
            if (resultCode == RESULT_OK) {
                prefs.edit().putBoolean(PREF_LOGGED_IN, true).apply();
                updateLoginUi();
                Toast.makeText(this, "登录成功", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_PLAY && resultCode == PlayerActivity.RESULT_LOGIN_REQUIRED) {
            prefs.edit().putBoolean(PREF_LOGGED_IN, false).apply();
            updateLoginUi();
            showLoginRequired();
        }
    }

    private void loadAll(final boolean refresh) {
        if (loading) return;
        loading = true;
        final int generation = ++loadGeneration;
        setLoading(true, refresh
                ? "正在刷新课程数据（重新下载教材索引）…"
                : "正在加载课程目录…首次加载需要下载教材索引，请稍等");
        final Context context = getApplicationContext();
        executor.execute(() -> {
            try {
                Repo.TagBook book = Repo.loadTags(context, refresh);
                List<Repo.Material> loadedMaterials = Repo.loadMaterials(context, refresh);
                List<Repo.TagNode> path = preferredPath(book, loadedMaterials);
                Repo.Material chosen = Repo.findMaterial(loadedMaterials, path);
                List<Repo.LessonGroup> loadedGroups = chosen == null
                        ? new ArrayList<Repo.LessonGroup>()
                        : Repo.loadLessonGroups(context, chosen, refresh);
                ui.post(() -> {
                    if (generation != loadGeneration) return;
                    loading = false;
                    applyLoaded(book, loadedMaterials, path, chosen, loadedGroups);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (generation != loadGeneration) return;
                    loading = false;
                    setLoading(false, null);
                    tvStatus.setText("加载失败：" + readable(e));
                    Toast.makeText(MainActivity.this, "加载失败，请检查网络后点刷新", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private List<Repo.TagNode> preferredPath(Repo.TagBook book, List<Repo.Material> all) {
        String saved = prefs.getString(PREF_PATH, "");
        if (!saved.isEmpty()) {
            List<Repo.TagNode> path = Repo.resolvePath(book, saved.split("\\|"));
            if (path != null && Repo.findMaterial(all, path) != null) return path;
        }
        List<Repo.TagNode> fallback = Repo.resolvePath(book, Repo.DEFAULT_PATH);
        if (fallback != null && Repo.findMaterial(all, fallback) != null) return fallback;
        return new ArrayList<>();
    }

    private void savePath(List<Repo.TagNode> path) {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < path.size(); i++) {
            if (i > 0) value.append('|');
            value.append(path.get(i).id);
        }
        prefs.edit().putString(PREF_PATH, value.toString()).apply();
    }

    private void applyLoaded(Repo.TagBook book, List<Repo.Material> all,
                             List<Repo.TagNode> path, Repo.Material chosen,
                             List<Repo.LessonGroup> loadedGroups) {
        tagBook = book;
        materials = all;
        selected = new ArrayList<>(path);
        material = chosen;
        lessonGroups = loadedGroups;
        updateFilterText();
        if (chosen != null) {
            savePath(path);
            tvBook.setText(chosen.title);
            setLoading(false, null);
            bindDirectory();
            tvStatus.setText("共 " + Repo.countLessons(lessonGroups)
                    + " 个课程 · 一级目录按 OK 展开/折叠，二级目录按 OK 播放");
            lessonList.requestFocus();
        } else {
            tvBook.setText("没有找到匹配的教材");
            setLoading(false, null);
            lessonGroups = new ArrayList<>();
            bindDirectory();
            tvStatus.setText("当前分类没有课程，请点“选择课程”重新选择");
            btnPick.requestFocus();
        }
    }

    private static final class DirectoryRow {
        final Repo.LessonGroup group;
        final Repo.Lesson lesson;
        final int level;

        DirectoryRow(Repo.LessonGroup group, Repo.Lesson lesson, int level) {
            this.group = group;
            this.lesson = lesson;
            this.level = level;
        }
    }

    private void bindDirectory() {
        directoryRows.clear();
        for (Repo.LessonGroup group : lessonGroups) {
            flattenDirectory(group, 0);
        }
        directoryAdapter = new DirectoryAdapter();
        lessonList.setAdapter(directoryAdapter);
        lessonList.setSelection(0);
    }

    private void flattenDirectory(Repo.LessonGroup group, int level) {
        if (group.children.isEmpty()) {
            for (Repo.Lesson lesson : group.lessons) {
                directoryRows.add(new DirectoryRow(null, lesson, level));
            }
            return;
        }
        directoryRows.add(new DirectoryRow(group, null, level));
        if (!group.expanded) return;
        for (Repo.LessonGroup child : group.children) {
            flattenDirectory(child, level + 1);
        }
        for (Repo.Lesson lesson : group.lessons) {
            directoryRows.add(new DirectoryRow(null, lesson, level + 1));
        }
    }

    private final class DirectoryAdapter extends BaseAdapter {
        @Override public int getCount() { return directoryRows.size(); }
        @Override public Object getItem(int position) { return directoryRows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView tv;
            if (convertView instanceof TextView) {
                tv = (TextView) convertView;
            } else {
                tv = (TextView) getLayoutInflater().inflate(
                        R.layout.item_lesson, parent, false);
            }
            DirectoryRow row = directoryRows.get(position);
            float density = getResources().getDisplayMetrics().density;
            if (row.group != null) {
                int left = Math.round((24 + row.level * 32) * density);
                tv.setPadding(left, Math.round(12 * density),
                        Math.round(24 * density), Math.round(12 * density));
                tv.setText((row.group.expanded ? "▾  " : "▸  ") + row.group.title);
                tv.setTextColor(Color.parseColor("#FFC857"));
                tv.setTypeface(Typeface.DEFAULT_BOLD);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
            } else {
                int left = Math.round((52 + row.level * 32) * density);
                tv.setPadding(left, Math.round(12 * density),
                        Math.round(24 * density), Math.round(12 * density));
                tv.setText(row.lesson == null ? "" : row.lesson.title);
                tv.setTextColor(Color.parseColor("#F4F7FB"));
                tv.setTypeface(Typeface.DEFAULT);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 27);
            }
            return tv;
        }
    }

    private void updateFilterText() {
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < selected.size(); i++) {
            if (i > 0) label.append("  ›  ");
            label.append(selected.get(i).name);
        }
        if (label.length() == 0) label.append("请选择课程分类");
        tvFilter.setText(label.toString());
    }

    private void setLoading(boolean busy, String status) {
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        btnPick.setEnabled(!busy);
        btnRefresh.setEnabled(!busy);
        if (status != null) tvStatus.setText(status);
    }

    private void onPickCourse() {
        if (loading || tagBook == null || materials == null) {
            Toast.makeText(this, "课程目录还在加载，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        showTagDialog(new ArrayList<>());
    }

    private void showTagDialog(final List<Repo.TagNode> prefix) {
        List<Repo.TagNode> candidates = new ArrayList<>();
        for (Repo.TagNode option : Repo.nextOptions(tagBook, prefix)) {
            List<Repo.TagNode> test = new ArrayList<>(prefix);
            test.add(option);
            if (Repo.hasMaterial(materials, test)) candidates.add(option);
        }
        if (candidates.isEmpty()) {
            Toast.makeText(this, "这个分类下暂无课程，请换一个选项", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] labels = new String[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) labels[i] = candidates.get(i).name;
        final List<Repo.TagNode> choice = candidates;
        new AlertDialog.Builder(this)
                .setTitle("请选择" + Repo.groupTitle(tagBook, prefix))
                .setItems(labels, (dialog, which) -> {
                    Repo.TagNode chosen = choice.get(which);
                    List<Repo.TagNode> next = new ArrayList<>(prefix);
                    next.add(chosen);
                    if (chosen.children == null || chosen.children.isEmpty()) {
                        loadForPath(next);
                    } else {
                        showTagDialog(next);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void loadForPath(final List<Repo.TagNode> path) {
        if (loading) return;
        selected = new ArrayList<>(path);
        savePath(selected);
        updateFilterText();
        loading = true;
        final int generation = ++loadGeneration;
        setLoading(true, "正在加载课程…");
        final Context context = getApplicationContext();
        executor.execute(() -> {
            try {
                final Repo.Material chosen = Repo.findMaterial(materials, path);
                if (chosen == null) throw new Exception("该分类下暂无课程");
                final List<Repo.LessonGroup> loaded =
                        Repo.loadLessonGroups(context, chosen, false);
                ui.post(() -> {
                    if (generation != loadGeneration) return;
                    loading = false;
                    material = chosen;
                    lessonGroups = loaded;
                    tvBook.setText(chosen.title);
                    bindDirectory();
                    setLoading(false, null);
                    tvStatus.setText("共 " + Repo.countLessons(lessonGroups)
                            + " 个课程 · 一级目录按 OK 展开/折叠，二级目录按 OK 播放");
                    lessonList.requestFocus();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (generation != loadGeneration) return;
                    loading = false;
                    setLoading(false, "加载失败：" + readable(e));
                    Toast.makeText(MainActivity.this, "该分类加载失败", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private void onDirectoryItemClicked(int position) {
        if (position < 0 || position >= directoryRows.size() || material == null) return;
        DirectoryRow row = directoryRows.get(position);
        if (row.group != null) {
            row.group.expanded = !row.group.expanded;
            bindDirectory();
            for (int i = 0; i < directoryRows.size(); i++) {
                if (directoryRows.get(i).group == row.group) {
                    lessonList.setSelection(i);
                    break;
                }
            }
            lessonList.requestFocus();
            return;
        }
        if (row.lesson != null) onLessonClicked(row.lesson);
    }

    private void onLessonClicked(Repo.Lesson lesson) {
        if (lesson == null || material == null) return;
        if (!loggedIn()) {
            showLoginRequired();
            return;
        }
        Intent intent = new Intent(this, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_URL, Repo.playUrl(material, lesson));
        intent.putExtra(PlayerActivity.EXTRA_TITLE, lesson.title);
        startActivityForResult(intent, REQ_PLAY);
    }

    private void showLoginRequired() {
        new AlertDialog.Builder(this)
                .setTitle("需要登录")
                .setMessage("播放课程视频需要先登录。现在用手机扫码登录吗？")
                .setPositiveButton("扫码登录", (dialog, which) -> openLogin())
                .setNegativeButton("取消", null)
                .show();
    }

    private static String readable(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }
}
