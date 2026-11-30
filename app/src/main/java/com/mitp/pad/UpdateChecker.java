package com.mitp.pad;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 查 GitHub 上最新一个 Release，用来提示更新。只用 HttpURLConnection 加系统自带的 org.json，
 * 不引第三方库；请求在后台线程，结果回主线程。
 */
final class UpdateChecker {

    private static final String API =
            "https://api.github.com/repos/eosed/VirtualTouchpad/releases/latest";

    static final class Release {
        final String tag;
        final String url;
        final String notes;

        Release(String tag, String url, String notes) {
            this.tag = tag == null ? "" : tag.trim();
            this.url = url == null ? "" : url;
            this.notes = notes == null ? "" : notes;
        }
    }

    interface Callback {
        /** 成功时 r 非空；失败时 r 为空，error 是可以直接展示给用户的原因。 */
        void onResult(Release r, String error);
    }

    private UpdateChecker() {}

    static void check(final Callback cb) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Release r = null;
            String err = null;
            try {
                r = fetch();
            } catch (Exception e) {
                err = friendly(e);
            }
            final Release fr = r;
            final String fe = err;
            main.post(() -> cb.onResult(fr, fe));
        }, "update-check").start();
    }

    private static Release fetch() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(API).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "VirtualTouchpad-Android");
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = in.readLine()) != null) sb.append(line).append('\n');
            }
            JSONObject o = new JSONObject(sb.toString());
            return new Release(o.optString("tag_name"), o.optString("html_url"), o.optString("body"));
        } finally {
            conn.disconnect();
        }
    }

    /** 把异常翻成用户看得懂的一句话，别把英文堆栈直接甩给用户。 */
    private static String friendly(Exception e) {
        if (e instanceof java.net.UnknownHostException) {
            return "连不上 GitHub：域名解析失败，请检查网络或代理。";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "连接 GitHub 超时，请稍后重试。";
        }
        if (e instanceof IOException) return "网络请求失败：" + e.getMessage();
        return "GitHub 返回的内容无法解析：" + e.getMessage();
    }

    /** 远端版本号是否比本机新，例如 "v1.8.0" 比 "1.7.2" 新。 */
    static boolean isNewer(String remote, String local) {
        int[] a = parse(remote);
        int[] b = parse(local);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    /** "v1.8.0" → {1,8,0}；非数字尾巴（-beta 之类）忽略。 */
    private static int[] parse(String v) {
        if (v == null) return new int[0];
        String s = v.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String digits = parts[i].replaceAll("[^0-9].*$", "");
            try {
                out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
