package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;

/** Public API used by the current Girigiri website. */
public class Girigiri extends Spider {
    private static final String DEFAULT_HOST = "https://ani.girigirilove.com";
    private static final String DEFAULT_API = "https://m3u8.girigirilove.com/api.php";
    private static final String UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final int PAGE_SIZE = 24;
    private static final Pattern LEGACY_PLAY = Pattern.compile("^/playGV(\\d+)-(\\d+)-(\\d+)/?$");
    private String host = DEFAULT_HOST;
    private String apiBase = DEFAULT_API;
    private volatile boolean destroyed;

    @Override
    public void init(Context context, String extend) throws Exception {
        JSONObject options = new JSONObject(extend == null || extend.trim().isEmpty() ? "{}" : extend);
        host = base(options.optString("host", DEFAULT_HOST));
        apiBase = base(options.optString("apiBase", DEFAULT_API));
        destroyed = false;
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONObject result = listing("2", 1, new JSONObject());
        JSONArray classes = new JSONArray().put(new JSONObject().put("type_id", "2").put("type_name", "番剧"))
                .put(new JSONObject().put("type_id", "all").put("type_name", "全部"));
        result.put("class", classes);
        if (filter) {
            JSONArray choices = filters();
            result.put("filters", new JSONObject().put("2", choices).put("all", choices));
        }
        return result.toString();
    }

    @Override
    public String homeVideoContent() throws Exception {
        return listing("2", 1, new JSONObject()).toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSONObject params = new JSONObject();
        if (extend != null) for (String key : List.of("year", "area", "class", "version", "state", "lang", "orderby")) {
            String value = extend.get(key);
            if (value != null && !value.trim().isEmpty()) params.put(key.equals("orderby") ? key : "vod_" + key, value.trim());
        }
        return listing(tid, positive(pg), params).toString();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("Girigiri 搜索词不能为空");
        return listing("all", positive(pg), new JSONObject().put("vod_name", key.trim())).toString();
    }

    private JSONObject listing(String tid, int page, JSONObject params) throws Exception {
        if (!tid.equals("all")) params.put("type_id", positive(tid));
        params.put("offset", (long) (page - 1) * PAGE_SIZE).put("limit", PAGE_SIZE).put("user_id", "");
        JSONObject data = request("Vod/get_list", params);
        JSONArray rows = data.getJSONArray("rows");
        long total = data.getLong("total");
        int limit = data.getInt("limit");
        if (total < 0 || limit <= 0 || data.getLong("offset") != (long) (page - 1) * PAGE_SIZE)
            throw new IOException("Girigiri 分页数据无效");
        JSONArray videos = new JSONArray();
        for (int i = 0; i < rows.length(); i++) videos.put(video(rows.getJSONObject(i)));
        return new JSONObject().put("list", videos).put("page", page).put("pagecount", Math.max(1, (total + limit - 1) / limit))
                .put("limit", limit).put("total", total);
    }

    private JSONArray filters() throws Exception {
        JSONObject tags = request("Vod/getAllTagOption", new JSONObject());
        JSONArray result = new JSONArray();
        JSONArray years = request("Vod/get_year", new JSONObject().put("type_id_1", 0)).getJSONArray("rows");
        JSONArray reversed = new JSONArray();
        for (int i = years.length() - 1; i >= 0; i--) reversed.put(years.get(i));
        result.put(filter("year", "年份", reversed));
        result.put(filter("area", "季度", request("Vod/get_area", new JSONObject().put("type_id_1", 0)).getJSONArray("rows")));
        result.put(filter("class", "类型", tags.getJSONArray("vod_class")));
        result.put(filter("lang", "语言", tags.getJSONArray("vod_lang")));
        result.put(filter("version", "版本", tags.getJSONArray("vod_version")));
        result.put(filter("state", "原作", tags.getJSONArray("vod_state")));
        return result;
    }

    private static JSONObject filter(String key, String name, JSONArray values) throws Exception {
        JSONArray list = new JSONArray().put(new JSONObject().put("n", "全部").put("v", ""));
        for (int i = 0; i < values.length(); i++) list.put(new JSONObject().put("n", values.getString(i)).put("v", values.getString(i)));
        return new JSONObject().put("key", key).put("name", name).put("value", list);
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONArray result = new JSONArray();
        for (String rawId : ids) {
            String id = String.valueOf(positive(rawId));
            JSONObject data = detail(id);
            JSONObject item = video(data);
            String[] flags = data.getString("vod_play_from").split("\\$\\$\\$", -1);
            String[] groups = data.getString("vod_play_url").split("\\$\\$\\$", -1);
            if (flags.length != groups.length) throw new IOException("Girigiri 播放线路不匹配");
            List<String> names = new ArrayList<>(), playlists = new ArrayList<>();
            for (int line = 0; line < flags.length; line++) {
                String[] episodes = groups[line].split("#");
                List<String> values = new ArrayList<>();
                for (int index = 0; index < episodes.length; index++) {
                    String[] episode = episode(episodes[index]);
                    values.add(clean(episode[0]) + "$" + id + "~" + line + "~" + index);
                }
                if (!values.isEmpty()) {
                    names.add(clean(flags[line]));
                    playlists.add(String.join("#", values));
                }
            }
            if (playlists.isEmpty()) throw new IOException("Girigiri 没有可播放剧集");
            item.put("vod_play_from", String.join("$$$", names)).put("vod_play_url", String.join("$$$", playlists));
            result.put(item);
        }
        return new JSONObject().put("list", result).toString();
    }

    private JSONObject detail(String id) throws Exception {
        return request("Vod/get_detail", new JSONObject().put("vod_id", positive(id)).put("user_id", ""));
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        Matcher legacy = LEGACY_PLAY.matcher(id);
        String[] parts = legacy.matches() ? new String[]{legacy.group(1), String.valueOf(positive(legacy.group(2)) - 1),
                String.valueOf(positive(legacy.group(3)) - 1)} : id.split("~", -1);
        if (parts.length != 3) throw new IllegalArgumentException("Girigiri 播放编号无效");
        int line = Integer.parseInt(parts[1]), index = Integer.parseInt(parts[2]);
        JSONObject data = detail(parts[0]);
        String[] flags = data.getString("vod_play_from").split("\\$\\$\\$", -1);
        String[] groups = data.getString("vod_play_url").split("\\$\\$\\$", -1);
        if (line < 0 || line >= groups.length || groups.length != flags.length) throw new IOException("Girigiri 播放线路已变化");
        if (!legacy.matches() && !clean(flags[line]).equals(flag)) throw new IOException("Girigiri 播放线路已变化，请重新打开详情");
        String[] episodes = groups[line].split("#");
        if (index < 0 || index >= episodes.length) throw new IOException("Girigiri 剧集已变化");
        HttpUrl url = HttpUrl.parse(episode(episodes[index])[1]);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()) throw new IOException("Girigiri 媒体地址无效");
        boolean hls = url.encodedPath().endsWith(".m3u8");
        JSONObject result = new JSONObject().put("url", url.toString()).put("jx", 0)
                .put("parse", hls || url.encodedPath().endsWith(".mp4") ? 0 : 1).put("header", headers());
        if (hls) result.put("format", "application/x-mpegURL");
        return result.toString();
    }

    private JSONObject request(String path, JSONObject params) throws Exception {
        if (destroyed || Thread.currentThread().isInterrupted()) throw new IOException("Girigiri 请求已取消");
        JSONObject options = new JSONObject().put("params", params).put("headers", headers().put("Accept", "application/json"))
                .put("timeout", 15000).put("callTimeout", 20000);
        JSONObject response = new JSONObject(net.req(apiBase + "/" + path, options.toString()));
        if (response.has("error") && !response.isNull("error") && !response.optString("error").isEmpty()) throw new IOException("Girigiri 网络请求失败");
        if (response.getInt("code") != 200) throw new IOException("Girigiri HTTP " + response.getInt("code"));
        JSONObject payload = new JSONObject(response.getString("content"));
        if (payload.optInt("code") != 1 && payload.optInt("code") != 200) throw new IOException("Girigiri: " + payload.optString("msg", "接口失败"));
        if (destroyed || Thread.currentThread().isInterrupted()) throw new IOException("Girigiri 请求已取消");
        return payload.getJSONObject("info");
    }

    private JSONObject headers() throws Exception {
        return new JSONObject().put("User-Agent", UA).put("Referer", host + "/").put("Origin", host);
    }

    private static JSONObject video(JSONObject data) throws Exception {
        String id = String.valueOf(positive(String.valueOf(data.get("vod_id"))));
        String name = Jsoup.parse(data.getString("vod_name")).text();
        if (name.isEmpty()) throw new IOException("Girigiri 影片缺少名称");
        return new JSONObject().put("vod_id", id).put("vod_name", name).put("vod_pic", data.optString("vod_pic"))
                .put("vod_remarks", data.optString("vod_remarks")).put("vod_year", data.optString("vod_year"))
                .put("vod_actor", data.optString("vod_actor")).put("vod_director", data.optString("vod_director"))
                .put("vod_area", data.optString("vod_area")).put("type_name", data.optString("vod_class"))
                .put("vod_content", Jsoup.parse(data.optString("vod_content", data.optString("vod_blurb"))).text());
    }

    private static String[] episode(String value) throws IOException {
        String[] parts = value.split("\\$", 2);
        if (parts.length != 2 || parts[0].trim().isEmpty() || parts[1].trim().isEmpty()) throw new IOException("Girigiri 剧集数据无效");
        return new String[]{parts[0].trim(), parts[1].trim()};
    }

    private static int positive(String value) {
        if (!value.matches("[1-9][0-9]{0,8}")) throw new IllegalArgumentException("Girigiri 编号或页码无效");
        return Integer.parseInt(value);
    }

    private static String base(String value) {
        HttpUrl url = HttpUrl.parse(value.trim());
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty() || url.query() != null || url.fragment() != null)
            throw new IllegalArgumentException("Girigiri 需要 HTTP(S) 基础地址");
        return url.toString().replaceAll("/+$", "");
    }

    private static String clean(String text) {
        return text.replace('$', '＄').replace('#', '＃');
    }

    @Override
    public void destroy() {
        destroyed = true;
    }
}
