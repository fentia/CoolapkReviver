package io.github.fentia.coolapkreviver;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

// 把酷安出站请求头里的版本标识改写成服务端认可的新版本，让旧版客户端的 v6 接口恢复可用。
// 版本头统一由 AppConfig 生成、经 OkHttp 写入，因此直接 hook OkHttp 即可，无需依赖酷安的混淆类名。
//
// 版本号来源：内置兜底 -> 上次在线结果（远程 SharedPreferences）-> 进入软件后静默刷新。
// 首次启动用最新内置值（不等待），后台线程抓 vivo 商店详情，拿到更高版本就替换并持久化；
// 下次启动自动以上次结果为基础，无需重新内置。抓取失败 / 无变化 / 回退都会在 LSPosed 日志中输出。
public final class ModuleMain extends XposedModule {

    private static final String TAG = "CoolapkReviver";
    private static final String TARGET_PACKAGE = "com.coolapk.market";

    // 内置兜底版本（在线抓取失败 / 从未成功时的起点），保持在最新官方版本
    private static final String DEFAULT_VERSION_NAME = "16.7.5";
    private static final String DEFAULT_VERSION_CODE = "2612081";
    private static final String DEFAULT_API_VERSION = "16";
    // X-App-Supported 无在线来源，作为静态基线保持不变
    private static final String APP_SUPPORTED = "2310232";

    // vivo 商店酷安详情接口（appId=234834 即酷安），返回 version_name / version_code
    private static final String FETCH_URL =
            "https://h5-api.appstore.vivo.com.cn/detailInfo?appId=234834"
                    + "&imei=1234567890&av=18&app_version=2100&pictype=webp"
                    + "&frompage=messageh5&h5_websource=h5appstore"
                    + "&supportBundle=false&needDownloadUrl=false";
    private static final String PREFS = "coolapk_reviver_versions";
    private static final String KEY_NAME = "versionName";
    private static final String KEY_CODE = "versionCode";
    private static final String KEY_API = "apiVersion";

    private static final Pattern UA_VERSION = Pattern.compile("CoolMarket/[0-9][0-9A-Za-z.]*-[0-9]+");

    /** 不可变版本快照，经 volatile 字段发布。 */
    private static final class Snap {
        final String name;
        final String code;
        final String api;

        Snap(String name, String code, String api) {
            this.name = name;
            this.code = code;
            this.api = api;
        }

        @Override
        public String toString() {
            return name + "-" + code;
        }
    }

    private String processName;
    private boolean hooked;
    private volatile Snap active;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || hooked) {
            return;
        }
        hooked = true;

        boolean mainProcess = processName == null || TARGET_PACKAGE.equals(processName);
        active = loadPersisted();
        if (active == null) {
            active = new Snap(DEFAULT_VERSION_NAME, DEFAULT_VERSION_CODE, DEFAULT_API_VERSION);
        }

        try {
            Class<?> builder = Class.forName("okhttp3.Request$Builder", false, param.getClassLoader());
            hook(builder.getDeclaredMethod("header", String.class, String.class)).intercept(this::intercept);
            hook(builder.getDeclaredMethod("addHeader", String.class, String.class)).intercept(this::intercept);
            if (mainProcess) {
                log(Log.INFO, TAG, "hook ok: " + active.name + " / " + active.code + " / api " + active.api);
            }
            if (mainProcess) {
                fetchInBackground();
            }
        } catch (Throwable t) {
            if (mainProcess) {
                log(Log.ERROR, TAG, "hook failed: " + t);
            }
        }
    }

    private Object intercept(XposedInterface.Chain chain) throws Throwable {
        Object name = chain.getArg(0);
        Object value = chain.getArg(1);
        if (!(name instanceof String) || value == null) {
            return chain.proceed();
        }
        Snap snap = active;
        String replaced = map((String) name, String.valueOf(value), snap);
        if (replaced == null || replaced.equals(value)) {
            return chain.proceed();
        }
        return chain.proceed(new Object[]{name, replaced});
    }

    private String map(String name, String value, Snap snap) {
        switch (name) {
            case "X-App-Version":
                return snap.name;
            case "X-App-Code":
                return snap.code;
            case "X-Api-Version":
                return snap.api;
            case "X-App-Supported":
                return APP_SUPPORTED;
            case "User-Agent":
                Matcher matcher = UA_VERSION.matcher(value);
                return matcher.find()
                        ? matcher.replaceFirst("CoolMarket/" + snap.name + "-" + snap.code)
                        : null;
            default:
                return null;
        }
    }

    // ---------- 持久化（模块远程 SharedPreferences，跨进程共同可见） ----------

    private SharedPreferences prefs() {
        return getRemotePreferences(PREFS);
    }

    private Snap loadPersisted() {
        try {
            SharedPreferences p = prefs();
            String name = p.getString(KEY_NAME, null);
            String code = p.getString(KEY_CODE, null);
            String api = p.getString(KEY_API, null);
            if (name == null || code == null) {
                return null;
            }
            if (api == null || api.isEmpty()) {
                api = deriveApi(name);
            }
            return new Snap(name, code, api);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "load persisted versions failed: " + t);
            return null;
        }
    }

    private void persist(Snap snap) {
        try {
            prefs().edit()
                    .putString(KEY_NAME, snap.name)
                    .putString(KEY_CODE, snap.code)
                    .putString(KEY_API, snap.api)
                    .apply();
        } catch (Throwable t) {
            log(Log.WARN, TAG, "persist versions failed: " + t);
        }
    }

    private static String deriveApi(String versionName) {
        int dot = versionName.indexOf('.');
        return dot > 0 ? versionName.substring(0, dot) : versionName;
    }

    // ---------- 后台在线获取 ----------

    private void fetchInBackground() {
        Thread thread = new Thread(() -> fetchAndApply(), TAG + "-Fetch");
        thread.setDaemon(true);
        thread.start();
    }

    private void fetchAndApply() {
        Snap online;
        try {
            online = fetchOnline();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "fetch failed: " + t);
            return;
        }
        if (online == null) {
            log(Log.ERROR, TAG, "fetch failed: empty or invalid response");
            return;
        }

        Snap current = active;
        long currentCode = parseCode(current.code);
        long onlineCode = parseCode(online.code);

        if (onlineCode > currentCode) {
            active = online;
            persist(online);
            log(Log.INFO, TAG, "updated: " + current + " -> " + online);
        } else if (onlineCode == currentCode) {
            log(Log.INFO, TAG, "unchanged: " + online);
        } else {
            // 只升不降：在线值比当前低（商店回退/下架）时沿用当前，避免注入更旧版本
            log(Log.INFO, TAG, "online lower (" + online + "), keep " + current);
        }
    }

    private Snap fetchOnline() throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(FETCH_URL).openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(4000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            connection.setInstanceFollowRedirects(true);
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("http " + status);
            }
            StringBuilder sb = new StringBuilder(512);
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[512];
                int n;
                while ((n = reader.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
            }
            JSONObject json = new JSONObject(sb.toString());
            String name = json.optString("version_name", "");
            long code = json.optLong("version_code", 0L);
            if (name.isEmpty() || code <= 0L) {
                return null;
            }
            return new Snap(name, String.valueOf(code), deriveApi(name));
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static long parseCode(String code) {
        try {
            return Long.parseLong(code);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}