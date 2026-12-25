package com.smartedu.smartedutv;

import android.content.Context;
import android.net.Uri;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Public content endpoints discovered from basic.smartedu.cn's network calls. */
final class Repo {
    static final String TAGS_URL =
            "https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/tags/national_lesson_tag.json";
    static final String VERSION_URL =
            "https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/national_lesson/teachingmaterials/version/data_version.json";
    static final String RESOURCE_BASE =
            "https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/national_lesson/teachingmaterials/";
    static final String HOME_URL = "https://basic.smartedu.cn/";
    static final String LOGIN_URL = "https://auth.smartedu.cn/uias/login";

    static final String[] DEFAULT_PATH = {
            "e7bbb2de-0590-11ed-9c79-92fc3b3249d5",
            "e7bbd296-0590-11ed-9c79-92fc3b3249d5",
            "6a749654-0772-11ed-ac74-092ab92074e6",
            "44bee8bc-54e6-11ed-9c34-850ba61fa9f4",
            "ff8080814371757b014390f883db0453",
            "5136342961"
    };

    private Repo() {}

    static final class Material {
        final String id;
        final String title;
        final Set<String> tagIds;

        Material(String id, String title, Set<String> tagIds) {
            this.id = id;
            this.title = title;
            this.tagIds = tagIds;
        }
    }

    static final class Lesson {
        final String id;
        final String title;
        final String chapterId;
        final String classHourId;

        Lesson(String id, String title, String chapterId, String classHourId) {
            this.id = id;
            this.title = title;
            this.chapterId = chapterId;
            this.classHourId = classHourId;
        }
    }

    static final class LessonGroup {
        final String id;
        final String title;
        final List<LessonGroup> children = new ArrayList<>();
        final List<Lesson> lessons = new ArrayList<>();
        boolean expanded = true;

        LessonGroup(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    static final class TagNode {
        final String id;
        final String name;
        final JSONObject raw;
        final List<TagNode> children;

        TagNode(String id, String name, JSONObject raw, List<TagNode> children) {
            this.id = id;
            this.name = name;
            this.raw = raw;
            this.children = children;
        }
    }

    static final class TagBook {
        final JSONObject raw;
        final List<TagNode> roots;
        final String rootTitle;

        TagBook(JSONObject raw, List<TagNode> roots, String rootTitle) {
            this.raw = raw;
            this.roots = roots;
            this.rootTitle = rootTitle;
        }
    }

    private static final class Http {
        private static final String UA =
                "Mozilla/5.0 (Linux; Android 6.0.1; MiTV3S) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 SmartEduTV/1.0";

        static String get(String address) throws IOException {
            IOException last = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    return getOnce(address);
                } catch (IOException e) {
                    last = e;
                    try {
                        Thread.sleep(600L * (attempt + 1));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("请求被中断", interrupted);
                    }
                }
            }
            throw last == null ? new IOException("网络请求失败") : last;
        }

        private static String getOnce(String address) throws IOException {
            HttpURLConnection connection = null;
            try {
                URL url = new URL(address);
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(25000);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("User-Agent", UA);
                connection.setRequestProperty("Accept", "application/json, text/plain, */*");
                connection.setRequestProperty("Referer", HOME_URL);
                String cookie = CookieManager.getInstance().getCookie(address);
                if (cookie != null && !cookie.isEmpty()) {
                    connection.setRequestProperty("Cookie", cookie);
                }
                int code = connection.getResponseCode();
                InputStream stream = (code >= 200 && code < 300)
                        ? connection.getInputStream() : connection.getErrorStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (stream != null) {
                    try (InputStream in = stream) {
                        byte[] buffer = new byte[16384];
                        int read;
                        while ((read = in.read(buffer)) >= 0) {
                            out.write(buffer, 0, read);
                        }
                    }
                }
                String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + "：" + address);
                }
                return body;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
    }

    private static File cacheFile(Context context, String name) {
        return new File(context.getFilesDir(), name);
    }

    private static String readText(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeText(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static TagBook loadTags(Context context, boolean refresh) throws Exception {
        File file = cacheFile(context, "national_lesson_tag.json");
        if (!refresh && file.isFile()) {
            try {
                return parseTagBook(readText(file));
            } catch (Exception ignored) {
                // Fall through to the network.
            }
        }
        String json = Http.get(TAGS_URL);
        TagBook result = parseTagBook(json);
        writeText(file, json);
        return result;
    }

    private static TagBook parseTagBook(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONArray hierarchies = root.optJSONArray("hierarchies");
        return new TagBook(root, collectOptions(hierarchies), firstGroupTitle(hierarchies, "学段"));
    }

    private static String firstGroupTitle(JSONArray groups, String fallback) {
        if (groups != null) {
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (group == null) continue;
                String title = group.optString("hierarchy_name", "");
                if (!title.isEmpty()) return title;
            }
        }
        return fallback;
    }

    /**
     * The tag JSON interleaves named hierarchy wrappers ({"hierarchy_name": ...,
     * "children": [...]}) with actual tags. Return only the immediate next
     * selectable tags, flattening those wrappers.
     */
    private static List<TagNode> collectOptions(JSONArray array) {
        List<TagNode> result = new ArrayList<>();
        if (array == null) return result;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String tagId = item.optString("tag_id", "");
            if (!tagId.isEmpty()) {
                result.add(new TagNode(
                        tagId,
                        item.optString("tag_name", "未命名"),
                        item,
                        collectOptions(item.optJSONArray("hierarchies"))));
            } else {
                JSONArray children = item.optJSONArray("children");
                if (children != null) result.addAll(collectOptions(children));
            }
        }
        return result;
    }

    static List<TagNode> nextOptions(TagBook book, List<TagNode> prefix) {
        if (prefix == null || prefix.isEmpty()) return book.roots;
        return prefix.get(prefix.size() - 1).children;
    }

    static String groupTitle(TagBook book, List<TagNode> prefix) {
        if (prefix == null || prefix.isEmpty()) return book.rootTitle;
        JSONObject node = prefix.get(prefix.size() - 1).raw;
        String title = firstGroupTitle(node.optJSONArray("hierarchies"), "");
        return title.isEmpty() ? "请选择" : title;
    }

    static List<TagNode> resolvePath(TagBook book, String[] ids) {
        if (ids == null || ids.length == 0) return null;
        List<TagNode> path = new ArrayList<>();
        List<TagNode> options = book.roots;
        for (String id : ids) {
            TagNode found = null;
            for (TagNode candidate : options) {
                if (candidate.id.equals(id)) {
                    found = candidate;
                    break;
                }
            }
            if (found == null) return null;
            path.add(found);
            options = found.children;
        }
        return path;
    }

    static List<Material> loadMaterials(Context context, boolean refresh) throws Exception {
        File file = cacheFile(context, "materials.json");
        if (!refresh && file.isFile()) {
            try {
                return parseMaterials(new JSONArray(readText(file)));
            } catch (Exception ignored) {
                // Fall through to the network.
            }
        }
        JSONObject version = new JSONObject(Http.get(VERSION_URL));
        JSONArray urls = version.optJSONArray("urls");
        JSONArray all = new JSONArray();
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                String partUrl = urls.optString(i, "");
                if (partUrl.isEmpty()) continue;
                JSONArray part = new JSONArray(Http.get(partUrl));
                for (int j = 0; j < part.length(); j++) all.put(part.get(j));
            }
        }
        if (all.length() == 0) throw new IOException("教材目录为空");
        writeText(file, all.toString());
        return parseMaterials(all);
    }

    private static List<Material> parseMaterials(JSONArray all) {
        List<Material> result = new ArrayList<>(all.length());
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) continue;
            String status = item.optString("status", "ONLINE");
            if (!"ONLINE".equals(status)) continue;
            String id = item.optString("id", "");
            if (id.isEmpty()) continue;
            Set<String> tagIds = new HashSet<>();
            JSONArray tags = item.optJSONArray("tag_list");
            if (tags != null) {
                for (int j = 0; j < tags.length(); j++) {
                    JSONObject tag = tags.optJSONObject(j);
                    if (tag != null) tagIds.add(tag.optString("tag_id", ""));
                }
            }
            result.add(new Material(id, item.optString("title", "未命名课程"), tagIds));
        }
        return result;
    }

    static boolean hasMaterial(List<Material> materials, List<TagNode> path) {
        return findMaterial(materials, path) != null;
    }

    static Material findMaterial(List<Material> materials, List<TagNode> path) {
        if (materials == null || path == null || path.isEmpty()) return null;
        outer:
        for (Material material : materials) {
            for (TagNode node : path) {
                if (!material.tagIds.contains(node.id)) continue outer;
            }
            return material;
        }
        return null;
    }

    static List<Lesson> loadLessons(Context context, Material material, boolean refresh)
            throws Exception {
        File file = cacheFile(context, "lessons_" + material.id + ".json");
        if (!refresh && file.isFile()) {
            try {
                return parseLessons(new JSONArray(readText(file)));
            } catch (Exception ignored) {
                // Fall through to the network.
            }
        }
        String partsUrl = RESOURCE_BASE + material.id + "/resources/parts.json";
        JSONArray parts = new JSONArray(Http.get(partsUrl));
        JSONArray rows = new JSONArray();
        for (int p = 0; p < parts.length(); p++) {
            String partUrl = parts.optString(p, "");
            if (partUrl.isEmpty()) continue;
            JSONArray part = new JSONArray(Http.get(partUrl));
            for (int i = 0; i < part.length(); i++) {
                JSONObject item = part.optJSONObject(i);
                if (item == null) continue;
                if (!"national_lesson".equals(item.optString("resource_type_code", ""))) continue;
                String id = item.optString("id", "");
                if (id.isEmpty()) continue;
                String chapterId = lastChapterId(item);
                JSONObject row = new JSONObject();
                row.put("id", id);
                row.put("title", item.optString("title", "未命名课程"));
                row.put("chapterId", chapterId == null ? "" : chapterId);
                row.put("classHourId", firstClassHourId(item));
                rows.put(row);
            }
        }
        if (rows.length() == 0) throw new IOException("没有找到课程资源");
        writeText(file, rows.toString());
        return parseLessons(rows);
    }

    /**
     * Combine the official chapter tree (two levels for the current national
     * lesson books) with the lesson resources. Each first-level chapter becomes
     * an expandable group and its child_nodes become the second-level lessons.
     */
    static List<LessonGroup> loadLessonGroups(Context context, Material material, boolean refresh)
            throws Exception {
        List<Lesson> allLessons = loadLessons(context, material, refresh);
        JSONArray tree = loadTreeJson(context, material, refresh);
        Map<String, List<Lesson>> remaining = new LinkedHashMap<>();
        for (Lesson lesson : allLessons) {
            String key = lesson.chapterId == null ? "" : lesson.chapterId;
            if (key.isEmpty()) key = "__ungrouped__";
            List<Lesson> bucket = remaining.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                remaining.put(key, bucket);
            }
            bucket.add(lesson);
        }

        List<LessonGroup> roots = new ArrayList<>();
        for (int i = 0; i < tree.length(); i++) {
            JSONObject node = tree.optJSONObject(i);
            if (node == null) continue;
            LessonGroup group = buildLessonGroup(node, remaining);
            if (group != null) roots.add(group);
        }

        if (!remaining.isEmpty()) {
            LessonGroup other = new LessonGroup("__other__", "其他课程");
            for (List<Lesson> bucket : remaining.values()) other.lessons.addAll(bucket);
            if (!other.lessons.isEmpty()) roots.add(other);
        }
        if (roots.isEmpty()) {
            LessonGroup all = new LessonGroup("__all__", "全部课程");
            all.lessons.addAll(allLessons);
            roots.add(all);
        }
        return roots;
    }

    private static JSONArray loadTreeJson(Context context, Material material, boolean refresh)
            throws Exception {
        File file = cacheFile(context, "tree_" + material.id + ".json");
        if (!refresh && file.isFile()) {
            try {
                return new JSONArray(readText(file));
            } catch (Exception ignored) {
                // Fall through to the network.
            }
        }
        String url = "https://s-file-1.ykt.cbern.com.cn/zxx/ndrv2/national_lesson/trees/"
                + material.id + ".json";
        String json = Http.get(url);
        writeText(file, json);
        return new JSONArray(json);
    }

    private static LessonGroup buildLessonGroup(JSONObject node,
                                                Map<String, List<Lesson>> remaining) {
        LessonGroup group = new LessonGroup(
                node.optString("id", ""),
                node.optString("title", "未命名目录"));
        List<Lesson> own = remaining.remove(group.id);
        if (own != null) group.lessons.addAll(own);
        JSONArray children = node.optJSONArray("child_nodes");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                JSONObject child = children.optJSONObject(i);
                if (child == null) continue;
                LessonGroup childGroup = buildLessonGroup(child, remaining);
                if (childGroup != null) group.children.add(childGroup);
            }
        }
        if (group.children.isEmpty() && group.lessons.isEmpty()) return null;
        return group;
    }

    static int countLessons(List<LessonGroup> groups) {
        int count = 0;
        for (LessonGroup group : groups) {
            count += group.lessons.size();
            count += countLessons(group.children);
        }
        return count;
    }

    private static List<Lesson> parseLessons(JSONArray rows) {
        List<Lesson> result = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            result.add(new Lesson(
                    row.optString("id", ""),
                    row.optString("title", "未命名课程"),
                    row.optString("chapterId", ""),
                    row.optString("classHourId", "lesson_1")));
        }
        return result;
    }

    private static String lastChapterId(JSONObject item) {
        JSONArray paths = item.optJSONArray("chapter_paths");
        if (paths != null && paths.length() > 0) {
            String path = paths.optString(0, "");
            int slash = path.lastIndexOf('/');
            String candidate = slash >= 0 ? path.substring(slash + 1) : path;
            if (!candidate.isEmpty()) return candidate;
        }
        JSONArray ids = item.optJSONArray("chapter_ids");
        if (ids != null && ids.length() > 0) return ids.optString(ids.length() - 1, "");
        return null;
    }

    private static String firstClassHourId(JSONObject item) {
        String value = "lesson_1";
        JSONObject cp = item.optJSONObject("custom_properties");
        if (cp != null) {
            JSONObject ext = cp.optJSONObject("ext_properties");
            if (ext != null) {
                JSONArray lessons = ext.optJSONArray("lesson_list");
                if (lessons != null && lessons.length() > 0) {
                    String raw = lessons.optString(0, "lesson_1");
                    int dot = raw.indexOf('.');
                    value = dot > 0 ? raw.substring(0, dot) : raw;
                }
            }
        }
        return value.isEmpty() ? "lesson_1" : value;
    }

    /** This is the URL opened by the official "我是中国人" course card. */
    static String playUrl(Material material, Lesson lesson) {
        Uri.Builder builder = Uri.parse("https://basic.smartedu.cn/syncClassroom/classActivity")
                .buildUpon();
        builder.appendQueryParameter("activityId", lesson.id);
        if (lesson.chapterId != null && !lesson.chapterId.isEmpty()) {
            builder.appendQueryParameter("chapterId", lesson.chapterId);
        }
        builder.appendQueryParameter("teachingmaterialId", material.id);
        builder.appendQueryParameter("fromPrepare", "0");
        builder.appendQueryParameter("classHourId", lesson.classHourId);
        return builder.build().toString();
    }
}
