package com.antigravity.mobilezh;

import android.app.Application;
import android.content.res.Resources;
import android.text.BoringLayout;
import android.text.Editable;
import android.text.Html;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * AntigravityMobileZh v1.0.2 (LSPosed Modern API 102)
 *
 * Dual-layer non-invasive Simplified Chinese localization for Google Antigravity Mobile
 * (com.google.android.apps.antigravity):
 *
 * Layer 1 (Resource table hooks):
 *   Hooks Resources.getText / getString / getQuantityText / getQuantityString by stable Android
 *   resource entry name (cached O(1) per 0x7f resource ID). Survives upstream APK updates without
 *   breaking Google's signature or Play Integrity / OAuth sign-in.
 *
 * Layer 2 (Dynamic server-driven & QuickJS UI label hooks):
 *   Hooks StaticLayout.Builder.obtain, BoringLayout.isBoring/make, AND BoringLayout constructors
 *   (used by Jetpack Compose on API 33+). Properly preserves Jetpack Compose Material 3 uniform
 *   paragraph spans (LineHeightStyleSpan, LetterSpacingSpan, etc. on SpannableString) while
 *   strictly skipping Editable inputs and partial-span Markdown/chat text.
 */
public class AntigravityMobileZhModule extends XposedModule {

    private static final String TAG = "AntigravityZh";
    private static final String MODULE_PKG = "com.antigravity.mobilezh";
    private static final String TARGET_PKG = "com.google.android.apps.antigravity";
    private static final String ASSET_STRINGS = "assets/zh_cn_strings.json";
    private static final String ASSET_PLURALS = "assets/zh_cn_plurals.json";
    private static final String ASSET_DYNAMIC = "assets/zh_cn_dynamic.json";
    private static final String OVERRIDE_PATH = "/data/local/tmp/agy_mobile_zh_override.json";
    private static final String MISS_SENTINEL = "\u0000__AGY_ZH_MISS__\u0000";

    // Strict anchored regexes for server-driven Usage/Quota & QuickJS UI labels
    private static final Pattern RE_UPGRADE_PLAN = Pattern.compile(
            "^You can upgrade to a (.+?) plan to receive higher rate limits\\.$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_UPGRADE_SIMPLE = Pattern.compile(
            "^You can upgrade to (.+?) to receive higher rate limits\\.$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_USED_LIMIT_REFRESH = Pattern.compile(
            "^You have used (some|all) of your (.+?) limit, it will (?:fully )?(?:refresh|reset) in (.+)\\.$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_NOT_USED_LIMIT = Pattern.compile(
            "^You have not used any of your (.+?) limit\\.$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_YOUR_LIMIT_REFRESH = Pattern.compile(
            "^Your (.+?) limit will (?:fully )?(?:refresh|reset) in (.+)\\.$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_OF_WEEKLY = Pattern.compile(
            "^(\\d+%)\\s+of\\s+(.+?)\\s+weekly limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_OF_5H = Pattern.compile(
            "^(\\d+%)\\s+of\\s+(.+?)\\s+5-hour limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_OF_DAILY = Pattern.compile(
            "^(\\d+%)\\s+of\\s+(.+?)\\s+daily limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_OF_LIMIT = Pattern.compile(
            "^(\\d+%)\\s+of\\s+(.+?)\\s+limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_WEEKLY_REMAINS = Pattern.compile(
            "^(.+?)\\s+weekly limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_5H_REMAINS = Pattern.compile(
            "^(.+?)\\s+5-hour limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_DAILY_REMAINS = Pattern.compile(
            "^(.+?)\\s+daily limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_HOURLY_REMAINS = Pattern.compile(
            "^(.+?)\\s+hourly limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_LIMIT_REMAINS = Pattern.compile(
            "^(.+?)\\s+limit remains$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_WEEKLY_LIMIT = Pattern.compile(
            "^(.+?)\\s+weekly limit$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_5H_LIMIT = Pattern.compile(
            "^(.+?)\\s+5-hour limit$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_DAILY_LIMIT = Pattern.compile(
            "^(.+?)\\s+daily limit$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_REMAINING = Pattern.compile(
            "^(\\d+%)\\s+remaining$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PCT_USED = Pattern.compile(
            "^(\\d+%)\\s+used$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_RESETS_IN = Pattern.compile("^Resets in\\s+(.+)$");
    private static final Pattern RE_RESETS_AT = Pattern.compile("^Resets\\s+(.+)$");
    private static final Pattern RE_WORKING_DIR = Pattern.compile("^Working directory:\\s*(.+)$");
    private static final Pattern RE_UNAVAIL_REMOTE = Pattern.compile("^(.+?)\\s+is unavailable for Remote Control\\.$");
    private static final Pattern RE_MODELS_SUFFIX = Pattern.compile("^(.+?)\\s+models$", Pattern.CASE_INSENSITIVE);

    private final Set<String> mInstalledPackages =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Set<Executable> mHookedExecutables =
            Collections.newSetFromMap(new ConcurrentHashMap<Executable, Boolean>());

    private volatile Map<String, String> mStringMap = Collections.emptyMap();
    private volatile Map<String, String> mPluralMap = Collections.emptyMap();
    private volatile Map<String, String> mDynamicExactMap = Collections.emptyMap();
    private volatile Map<String, String> mDynamicLowerMap = Collections.emptyMap();
    private volatile Map<String, String> mGroupPrefixMap = Collections.emptyMap();

    private final ConcurrentHashMap<Integer, String> mStringIdCache = new ConcurrentHashMap<Integer, String>(2048);
    private final ConcurrentHashMap<Integer, String> mPluralIdCache = new ConcurrentHashMap<Integer, String>(64);
    private final ConcurrentHashMap<String, CharSequence> mHtmlCache = new ConcurrentHashMap<String, CharSequence>(32);
    private final ConcurrentHashMap<String, String> mDynamicCache = new ConcurrentHashMap<String, String>(256);
    private final AtomicInteger mHitCounter = new AtomicInteger(0);
    private final AtomicInteger mDynHitCounter = new AtomicInteger(0);

    private volatile String mProcessName = "";
    private volatile String mTargetPkg;
    private volatile ClassLoader mTargetClassLoader;

    public AntigravityMobileZhModule() {
        super();
    }

    private static boolean isTargetProcess(String procName) {
        if (procName == null) return false;
        return TARGET_PKG.equals(procName) || procName.startsWith(TARGET_PKG + ":");
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        mProcessName = (param != null && param.getProcessName() != null) ? param.getProcessName() : "";
        if (param == null || param.isSystemServer() || !isTargetProcess(mProcessName)) {
            detach();
            return;
        }
        loadDictionaries();
        log(Log.INFO, TAG, "Loaded v1.0.2 in process=" + mProcessName
                + ", strings=" + mStringMap.size()
                + ", plurals=" + mPluralMap.size()
                + ", dynamic=" + mDynamicExactMap.size()
                + ", api=" + getApiVersion());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (param == null) return;
        String pkg = param.getPackageName();
        if (MODULE_PKG.equals(pkg)) {
            detach();
            return;
        }
        if (!TARGET_PKG.equals(pkg)) {
            return;
        }
        if (mStringMap.isEmpty()) {
            loadDictionaries();
        }
        installHooksForPackage(pkg, param.getClassLoader());
    }

    @Override
    public boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        clearCaches();
        param.setSavedInstanceState(new Object[]{ mTargetPkg, mTargetClassLoader });
        return true;
    }

    @Override
    public void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        for (XposedInterface.HookHandle h : param.getOldHookHandles()) {
            try {
                h.unhook();
            } catch (Throwable ignored) {
            }
        }
        mInstalledPackages.clear();
        mHookedExecutables.clear();
        clearCaches();
        mHitCounter.set(0);
        mDynHitCounter.set(0);

        mProcessName = (param != null && param.getProcessName() != null) ? param.getProcessName() : "";
        if (param == null || param.isSystemServer() || !isTargetProcess(mProcessName)) {
            detach();
            return;
        }

        loadDictionaries();

        Object saved = param.getSavedInstanceState();
        if (saved instanceof Object[]) {
            Object[] arr = (Object[]) saved;
            if (arr.length >= 2 && arr[0] instanceof String && arr[1] instanceof ClassLoader) {
                mTargetPkg = (String) arr[0];
                mTargetClassLoader = (ClassLoader) arr[1];
            }
        }
        if (mTargetPkg == null || mTargetClassLoader == null) {
            try {
                Object app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (app instanceof Application) {
                    Application a = (Application) app;
                    if (mTargetPkg == null) mTargetPkg = a.getPackageName();
                    if (mTargetClassLoader == null) mTargetClassLoader = a.getClassLoader();
                }
            } catch (Throwable ignored) {
            }
        }

        if (TARGET_PKG.equals(mTargetPkg) && mTargetClassLoader != null) {
            installHooksForPackage(mTargetPkg, mTargetClassLoader);
            log(Log.INFO, TAG, "Hot-reloaded v1.0.2: strings=" + mStringMap.size()
                    + ", plurals=" + mPluralMap.size()
                    + ", dynamic=" + mDynamicExactMap.size());
        }
    }

    private void clearCaches() {
        mStringIdCache.clear();
        mPluralIdCache.clear();
        mHtmlCache.clear();
        mDynamicCache.clear();
    }

    private void loadDictionaries() {
        Map<String, String> strMap = loadFlatJsonAsset(ASSET_STRINGS);
        Map<String, String> plMap = loadFlatJsonAsset(ASSET_PLURALS);
        Map<String, String> dynMap = new HashMap<String, String>(128);
        Map<String, String> grpMap = new HashMap<String, String>(32);

        JSONObject dynRoot = loadJsonObjectAsset(ASSET_DYNAMIC);
        if (dynRoot != null) {
            JSONObject exactObj = dynRoot.optJSONObject("exact");
            if (exactObj != null) mergeJsonInto(exactObj, dynMap);
            JSONObject grpObj = dynRoot.optJSONObject("group_prefixes");
            if (grpObj != null) mergeJsonInto(grpObj, grpMap);
        }

        try {
            File ov = new File(OVERRIDE_PATH);
            if (ov.isFile() && ov.canRead()) {
                String raw = readStreamUtf8(new FileInputStream(ov));
                JSONObject root = new JSONObject(raw);
                JSONObject sObj = root.optJSONObject("strings");
                if (sObj != null) {
                    mergeJsonInto(sObj, strMap);
                } else if (!root.has("plurals") && !root.has("dynamic")) {
                    mergeJsonInto(root, strMap);
                }
                JSONObject pObj = root.optJSONObject("plurals");
                if (pObj != null) mergeJsonInto(pObj, plMap);
                JSONObject dObj = root.optJSONObject("dynamic");
                if (dObj != null) mergeJsonInto(dObj, dynMap);
                log(Log.INFO, TAG, "Merged runtime override from " + OVERRIDE_PATH);
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Override load skipped: " + t.getMessage());
        }

        Map<String, String> lowerMap = new HashMap<String, String>(dynMap.size() * 2);
        for (Map.Entry<String, String> e : dynMap.entrySet()) {
            lowerMap.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }

        mStringMap = strMap;
        mPluralMap = plMap;
        mDynamicExactMap = dynMap;
        mDynamicLowerMap = lowerMap;
        mGroupPrefixMap = grpMap;
        clearCaches();
    }

    private JSONObject loadJsonObjectAsset(String assetPath) {
        ClassLoader cl = AntigravityMobileZhModule.class.getClassLoader();
        if (cl == null) return null;
        try {
            InputStream is = cl.getResourceAsStream(assetPath);
            if (is == null && assetPath.startsWith("assets/")) {
                is = cl.getResourceAsStream(assetPath.substring("assets/".length()));
            }
            if (is == null) {
                log(Log.WARN, TAG, "Missing bundled asset: " + assetPath);
                return null;
            }
            return new JSONObject(readStreamUtf8(is));
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed loading asset " + assetPath + ": " + t.getMessage(), t);
            return null;
        }
    }

    private Map<String, String> loadFlatJsonAsset(String assetPath) {
        Map<String, String> out = new HashMap<String, String>(2048);
        JSONObject obj = loadJsonObjectAsset(assetPath);
        if (obj != null) {
            mergeJsonInto(obj, out);
        }
        return out;
    }

    private static void mergeJsonInto(JSONObject obj, Map<String, String> dst) {
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = obj.opt(k);
            if (v instanceof String) {
                dst.put(k, (String) v);
            }
        }
    }

    private static String readStreamUtf8(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder(65536);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = br.read(buf)) >= 0) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private void hookProtective(Executable exec, XposedInterface.Hooker hooker) {
        if (exec == null || hooker == null || Modifier.isAbstract(exec.getModifiers())) return;
        if (!mHookedExecutables.add(exec)) return;
        try {
            hook(exec).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(hooker);
        } catch (Throwable t) {
            mHookedExecutables.remove(exec);
            log(Log.WARN, TAG, "hookProtective failed for " + exec + ": " + t.getMessage());
        }
    }

    private static boolean isAppResourceId(int id) {
        return (id >>> 24) == 0x7f;
    }

    private String lookupString(Resources res, int id) {
        if (!isAppResourceId(id) || res == null) return null;
        Integer key = Integer.valueOf(id);
        String cached = mStringIdCache.get(key);
        if (cached != null) {
            return MISS_SENTINEL.equals(cached) ? null : cached;
        }
        String translated = null;
        try {
            String entryName = res.getResourceEntryName(id);
            if (entryName != null) {
                translated = mStringMap.get(entryName);
            }
        } catch (Throwable ignored) {
        }
        mStringIdCache.put(key, translated != null ? translated : MISS_SENTINEL);
        if (translated != null) {
            int hits = mHitCounter.incrementAndGet();
            if (hits <= 5 || hits == 50 || hits == 200) {
                log(Log.INFO, TAG, "Resource hit #" + hits + " id=0x" + Integer.toHexString(id));
            }
        }
        return translated;
    }

    private String lookupPlural(Resources res, int id) {
        if (!isAppResourceId(id) || res == null) return null;
        Integer key = Integer.valueOf(id);
        String cached = mPluralIdCache.get(key);
        if (cached != null) {
            return MISS_SENTINEL.equals(cached) ? null : cached;
        }
        String translated = null;
        try {
            String entryName = res.getResourceEntryName(id);
            if (entryName != null) {
                translated = mPluralMap.get(entryName);
            }
        } catch (Throwable ignored) {
        }
        mPluralIdCache.put(key, translated != null ? translated : MISS_SENTINEL);
        return translated;
    }

    private CharSequence toCharSequence(String s) {
        if (s.indexOf('<') >= 0 && (s.contains("<a ") || s.contains("<b>") || s.contains("<i>") || s.contains("<u>"))) {
            CharSequence cached = mHtmlCache.get(s);
            if (cached != null) return cached;
            try {
                CharSequence spanned = Html.fromHtml(s, Html.FROM_HTML_MODE_COMPACT);
                mHtmlCache.put(s, spanned);
                return spanned;
            } catch (Throwable ignored) {
                return s;
            }
        }
        return s;
    }

    private String translateGroupLabel(String raw) {
        String trimmed = raw.trim();
        String mapped = mGroupPrefixMap.get(trimmed);
        if (mapped != null) return mapped;
        Matcher mm = RE_MODELS_SUFFIX.matcher(trimmed);
        if (mm.matches()) {
            return mm.group(1) + " 模型";
        }
        return trimmed;
    }

    private static String translateLimitWindow(String raw) {
        String low = raw.trim().toLowerCase(Locale.ROOT);
        if ("weekly".equals(low)) return "每周";
        if ("5-hour".equals(low) || "five hour".equals(low) || "five-hour".equals(low)) return " 5 小时";
        if ("daily".equals(low)) return "每日";
        if ("hourly".equals(low)) return "每小时";
        if ("monthly".equals(low)) return "每月";
        if ("session".equals(low)) return "会话";
        return raw.trim();
    }

    private static String translateDurationEn(String dur) {
        String out = dur.trim();
        out = out.replaceAll("\\b(\\d+)\\s*(?:days|day|d)\\b", "$1 天");
        out = out.replaceAll("\\b(\\d+)\\s*(?:hours|hour|hrs|hr|h)\\b", "$1 小时");
        out = out.replaceAll("\\b(\\d+)\\s*(?:minutes|minute|mins|min|m)\\b", "$1 分钟");
        out = out.replaceAll("\\b(\\d+)\\s*(?:seconds|second|secs|sec|s)\\b", "$1 秒");
        out = out.replace(", ", " ").replace(" and ", " ");
        return out.trim();
    }

    /**
     * Translates short dynamic server-driven/QuickJS UI labels (both plain String and Jetpack Compose
     * uniform-span SpannableString carrying LineHeightStyleSpan/LetterSpacingSpan).
     * Strictly skips Editable inputs and any Spanned with partial sub-range spans (Markdown/chat).
     */
    private CharSequence translateDynamicCharSequence(CharSequence seq) {
        if (seq == null || seq instanceof Editable) {
            return null;
        }
        int len = seq.length();
        if (len < 3 || len > 180) return null;

        // Fast CJK check: if already contains Chinese, skip immediately
        for (int i = 0; i < len; i++) {
            char c = seq.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return null;
            }
        }

        Spanned spanned = null;
        Object[] fullSpans = null;
        if (seq instanceof Spanned) {
            spanned = (Spanned) seq;
            Object[] all = spanned.getSpans(0, len, Object.class);
            if (all != null && all.length > 0) {
                for (Object sp : all) {
                    int s = spanned.getSpanStart(sp);
                    int e = spanned.getSpanEnd(sp);
                    // Partial sub-range span indicates rich Markdown/inline styled text -> DO NOT touch
                    if (s > 0 || e < len) {
                        return null;
                    }
                }
                fullSpans = all;
            }
        }

        String raw = seq.toString();
        String cached = mDynamicCache.get(raw);
        String zh;
        if (cached != null) {
            zh = MISS_SENTINEL.equals(cached) ? null : cached;
        } else {
            zh = matchDynamicRule(raw);
            if (mDynamicCache.size() > 1024) {
                mDynamicCache.clear();
            }
            mDynamicCache.put(raw, zh != null ? zh : MISS_SENTINEL);
            if (zh != null) {
                int hits = mDynHitCounter.incrementAndGet();
                if (hits <= 20 || hits == 50) {
                    log(Log.INFO, TAG, "Dynamic UI hit #" + hits + ": \"" + raw + "\" -> \"" + zh + "\"");
                }
            }
        }

        if (zh == null) return null;
        if (fullSpans != null && spanned != null) {
            SpannableString out = new SpannableString(zh);
            for (Object sp : fullSpans) {
                try {
                    out.setSpan(sp, 0, zh.length(), spanned.getSpanFlags(sp));
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
        return zh;
    }

    private String matchDynamicRule(String raw) {
        String exact = mDynamicExactMap.get(raw);
        if (exact != null) return exact;
        String lower = mDynamicLowerMap.get(raw.toLowerCase(Locale.ROOT));
        if (lower != null) return lower;

        Matcher m;
        m = RE_UPGRADE_PLAN.matcher(raw);
        if (m.matches()) return "你可以升级到 " + m.group(1) + " 方案以获得更高的速率限额。";

        m = RE_UPGRADE_SIMPLE.matcher(raw);
        if (m.matches()) return "你可以升级到 " + m.group(1) + " 以获得更高的速率限额。";

        m = RE_USED_LIMIT_REFRESH.matcher(raw);
        if (m.matches()) {
            String amount = "all".equalsIgnoreCase(m.group(1)) ? "全部" : "部分";
            String win = translateLimitWindow(m.group(2));
            String dur = translateDurationEn(m.group(3));
            return "你已使用" + amount + win + "限额，将于 " + dur + "后完全刷新。";
        }

        m = RE_NOT_USED_LIMIT.matcher(raw);
        if (m.matches()) return "你尚未使用" + translateLimitWindow(m.group(1)) + "限额。";

        m = RE_YOUR_LIMIT_REFRESH.matcher(raw);
        if (m.matches()) {
            return "你的" + translateLimitWindow(m.group(1)) + "限额将于 " + translateDurationEn(m.group(2)) + "后刷新。";
        }

        m = RE_PCT_OF_WEEKLY.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(2)) + "每周限额剩余 " + m.group(1);

        m = RE_PCT_OF_5H.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(2)) + " 5 小时限额剩余 " + m.group(1);

        m = RE_PCT_OF_DAILY.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(2)) + "每日限额剩余 " + m.group(1);

        m = RE_PCT_OF_LIMIT.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(2)) + "限额剩余 " + m.group(1);

        m = RE_WEEKLY_REMAINS.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "每周限额剩余";

        m = RE_5H_REMAINS.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + " 5 小时限额剩余";

        m = RE_DAILY_REMAINS.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "每日限额剩余";

        m = RE_HOURLY_REMAINS.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "每小时限额剩余";

        m = RE_LIMIT_REMAINS.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "限额剩余";

        m = RE_WEEKLY_LIMIT.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "每周限额";

        m = RE_5H_LIMIT.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + " 5 小时限额";

        m = RE_DAILY_LIMIT.matcher(raw);
        if (m.matches()) return translateGroupLabel(m.group(1)) + "每日限额";

        m = RE_PCT_REMAINING.matcher(raw);
        if (m.matches()) return "剩余 " + m.group(1);

        m = RE_PCT_USED.matcher(raw);
        if (m.matches()) return "已使用 " + m.group(1);

        m = RE_RESETS_IN.matcher(raw);
        if (m.matches()) return translateDurationEn(m.group(1)) + "后重置";

        m = RE_RESETS_AT.matcher(raw);
        if (m.matches()) return "将于 " + m.group(1) + " 重置";

        m = RE_WORKING_DIR.matcher(raw);
        if (m.matches()) return "工作目录：" + m.group(1);

        m = RE_UNAVAIL_REMOTE.matcher(raw);
        if (m.matches()) return m.group(1) + " 当前不可用于远程控制。";

        return null;
    }

    private void hookCharSeqArg0(Executable exec, final int paramCount) {
        hookProtective(exec, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object a0 = chain.getArg(0);
                if (a0 instanceof CharSequence) {
                    CharSequence zh = translateDynamicCharSequence((CharSequence) a0);
                    if (zh != null) {
                        Object[] args = new Object[paramCount];
                        args[0] = zh;
                        for (int i = 1; i < paramCount; i++) {
                            args[i] = chain.getArg(i);
                        }
                        return chain.proceed(args);
                    }
                }
                return chain.proceed();
            }
        });
    }

    private void installHooksForPackage(String pkg, ClassLoader cl) {
        if (pkg == null || cl == null || !mInstalledPackages.add(pkg)) return;
        mTargetPkg = pkg;
        mTargetClassLoader = cl;

        try {
            // === Layer 1: Resources hooks ===
            Method getText1 = Resources.class.getDeclaredMethod("getText", int.class);
            hookProtective(getText1, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg0 = chain.getArg(0);
                    if (self instanceof Resources && arg0 instanceof Integer) {
                        String zh = lookupString((Resources) self, ((Integer) arg0).intValue());
                        if (zh != null) {
                            return toCharSequence(zh);
                        }
                    }
                    return chain.proceed();
                }
            });

            Method getText2 = Resources.class.getDeclaredMethod("getText", int.class, CharSequence.class);
            hookProtective(getText2, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg0 = chain.getArg(0);
                    if (self instanceof Resources && arg0 instanceof Integer) {
                        String zh = lookupString((Resources) self, ((Integer) arg0).intValue());
                        if (zh != null) {
                            return toCharSequence(zh);
                        }
                    }
                    return chain.proceed();
                }
            });

            Method getString1 = Resources.class.getDeclaredMethod("getString", int.class);
            hookProtective(getString1, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg0 = chain.getArg(0);
                    if (self instanceof Resources && arg0 instanceof Integer) {
                        String zh = lookupString((Resources) self, ((Integer) arg0).intValue());
                        if (zh != null) {
                            return zh;
                        }
                    }
                    return chain.proceed();
                }
            });

            Method getQtyText = Resources.class.getDeclaredMethod("getQuantityText", int.class, int.class);
            hookProtective(getQtyText, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg0 = chain.getArg(0);
                    if (self instanceof Resources && arg0 instanceof Integer) {
                        String zh = lookupPlural((Resources) self, ((Integer) arg0).intValue());
                        if (zh != null) {
                            return toCharSequence(zh);
                        }
                    }
                    return chain.proceed();
                }
            });

            Method getQtyStr = Resources.class.getDeclaredMethod("getQuantityString", int.class, int.class);
            hookProtective(getQtyStr, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    Object arg0 = chain.getArg(0);
                    if (self instanceof Resources && arg0 instanceof Integer) {
                        String zh = lookupPlural((Resources) self, ((Integer) arg0).intValue());
                        if (zh != null) {
                            return zh;
                        }
                    }
                    return chain.proceed();
                }
            });

            // === Layer 2: Dynamic server-driven & QuickJS UI label hooks ===
            // 1. StaticLayout.Builder.obtain(CharSequence, int, int, TextPaint, int)
            Method slObtain = StaticLayout.Builder.class.getDeclaredMethod(
                    "obtain", CharSequence.class, int.class, int.class, TextPaint.class, int.class);
            hookProtective(slObtain, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    Object a1 = chain.getArg(1);
                    Object a2 = chain.getArg(2);
                    if (a0 instanceof CharSequence && a1 instanceof Integer && a2 instanceof Integer) {
                        CharSequence src = (CharSequence) a0;
                        int start = ((Integer) a1).intValue();
                        int end = ((Integer) a2).intValue();
                        if (start == 0 && end == src.length()) {
                            CharSequence zh = translateDynamicCharSequence(src);
                            if (zh != null) {
                                Object[] args = new Object[]{
                                        zh, Integer.valueOf(0), Integer.valueOf(zh.length()),
                                        chain.getArg(3), chain.getArg(4)
                                };
                                return chain.proceed(args);
                            }
                        }
                    }
                    return chain.proceed();
                }
            });

            // 2. BoringLayout.isBoring(...) and BoringLayout.make(...)
            for (Method m : BoringLayout.class.getDeclaredMethods()) {
                if ("isBoring".equals(m.getName()) || "make".equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length >= 2 && pts[0] == CharSequence.class) {
                        hookCharSeqArg0(m, pts.length);
                    }
                }
            }

            // 3. BoringLayout constructors (Jetpack Compose on API 33+ calls new BoringLayout(...) directly!)
            for (Constructor<?> ctor : BoringLayout.class.getDeclaredConstructors()) {
                Class<?>[] pts = ctor.getParameterTypes();
                if (pts.length >= 2 && pts[0] == CharSequence.class) {
                    hookCharSeqArg0(ctor, pts.length);
                }
            }

            log(Log.INFO, TAG, "Installed Layer-1 (Resources) + Layer-2 (Compose Spannable + Boring/StaticLayout) hooks for "
                    + pkg + " (strings=" + mStringMap.size()
                    + ", plurals=" + mPluralMap.size()
                    + ", dynamic=" + mDynamicExactMap.size() + ")");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to install hooks: " + t.getMessage(), t);
        }
    }
}
