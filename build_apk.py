import glob
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

MODULE_DIR = os.path.dirname(os.path.abspath(__file__))
LIBS_DIR = os.path.join(MODULE_DIR, "libs")
ASSETS_DIR = os.path.join(MODULE_DIR, "assets")
SRC_DIR = os.path.join(MODULE_DIR, "src")
BUILD_DIR = os.path.join(MODULE_DIR, "build")
CLASSES_DIR = os.path.join(BUILD_DIR, "classes")
BIN_DIR = os.path.join(MODULE_DIR, "bin")

APK_NAME = "AntigravityMobileZh-v1.0.1.apk"
FIXED_ZIP_DT = (1981, 1, 1, 0, 0, 0)
IS_WIN = os.name == "nt"


def find_sdk_dir():
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val and os.path.isdir(val):
            return val
    candidates = []
    if IS_WIN:
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            candidates.append(os.path.join(local_app, "Android", "Sdk"))
    else:
        home = os.path.expanduser("~")
        candidates.extend([
            os.path.join(home, "Android", "Sdk"),
            os.path.join(home, "Library", "Android", "sdk"),
        ])
    for c in candidates:
        if os.path.isdir(c):
            return c
    raise RuntimeError("Android SDK not found. Please set ANDROID_HOME or ANDROID_SDK_ROOT.")


def find_latest_subdir(parent, prefix=""):
    if not os.path.isdir(parent):
        raise RuntimeError(f"Directory not found: {parent}")
    entries = [d for d in os.listdir(parent) if os.path.isdir(os.path.join(parent, d)) and d.startswith(prefix)]
    if not entries:
        raise RuntimeError(f"No matching entries under {parent}")

    def ver_key(name):
        tail = name[len(prefix):] if prefix else name
        return [int(x) if x.isdigit() else 0 for x in tail.replace("-", ".").split(".")]

    entries.sort(key=ver_key, reverse=True)
    return os.path.join(parent, entries[0])


def find_tool(tool_dir, base_name):
    exts = (".bat", ".exe", "") if IS_WIN else ("",)
    for ext in exts:
        p = os.path.join(tool_dir, base_name + ext)
        if os.path.isfile(p):
            return p
    raise RuntimeError(f"Tool '{base_name}' not found in {tool_dir}")


def find_java_tool(base_name):
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        cand = os.path.join(java_home, "bin", base_name + (".exe" if IS_WIN else ""))
        if os.path.isfile(cand):
            return cand
    found = shutil.which(base_name)
    if found:
        return found
    raise RuntimeError(f"JDK tool '{base_name}' not found. Please install JDK 17+ and set JAVA_HOME or PATH.")


def sanitize_jar_for_d8(src_jar, dst_jar):
    """Strip JDK 21 unnamed MethodParameters attributes that trigger D8/R8 NPE."""
    def strip_cls(data):
        if data[:4] != b"\xca\xfe\xba\xbe":
            return data
        _, major, cp_count = struct.unpack_from(">HHH", data, 4)
        pos = 10
        cp_utf8 = {}
        i = 1
        while i < cp_count:
            tag = data[pos]
            pos += 1
            if tag == 1:
                ln = struct.unpack_from(">H", data, pos)[0]
                pos += 2
                cp_utf8[i] = data[pos:pos + ln]
                pos += ln
            elif tag in (7, 8, 16, 19, 20):
                pos += 2
            elif tag == 15:
                pos += 3
            elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
                pos += 4
            elif tag in (5, 6):
                pos += 8
                i += 1
            i += 1

        out = bytearray()
        out.extend(b"\xca\xfe\xba\xbe")
        out.extend(struct.pack(">HHH", 0, min(major, 61), cp_count))
        out.extend(data[10:pos])

        if_count = struct.unpack_from(">H", data, pos + 6)[0]
        hdr_len = 8 + 2 * if_count
        out.extend(data[pos:pos + hdr_len])
        pos += hdr_len

        def copy_members():
            nonlocal pos
            m_count = struct.unpack_from(">H", data, pos)[0]
            out.extend(data[pos:pos + 2])
            pos += 2
            for _ in range(m_count):
                out.extend(data[pos:pos + 6])
                pos += 6
                a_count = struct.unpack_from(">H", data, pos)[0]
                pos += 2
                kept = []
                for _ in range(a_count):
                    a_name_idx, a_len = struct.unpack_from(">HI", data, pos)
                    a_raw = data[pos:pos + 6 + a_len]
                    pos += 6 + a_len
                    if cp_utf8.get(a_name_idx) != b"MethodParameters":
                        kept.append(a_raw)
                out.extend(struct.pack(">H", len(kept)))
                for k in kept:
                    out.extend(k)

        copy_members()
        copy_members()

        ca_count = struct.unpack_from(">H", data, pos)[0]
        pos += 2
        kept_ca = []
        for _ in range(ca_count):
            a_name_idx, a_len = struct.unpack_from(">HI", data, pos)
            a_raw = data[pos:pos + 6 + a_len]
            pos += 6 + a_len
            if cp_utf8.get(a_name_idx) != b"MethodParameters":
                kept_ca.append(a_raw)
        out.extend(struct.pack(">H", len(kept_ca)))
        for k in kept_ca:
            out.extend(k)
        return bytes(out)

    with zipfile.ZipFile(src_jar, "r") as zin, zipfile.ZipFile(dst_jar, "w", zipfile.ZIP_DEFLATED) as zout:
        for info in sorted(zin.infolist(), key=lambda item: item.filename):
            raw = zin.read(info.filename)
            if info.filename.endswith(".class"):
                raw = strip_cls(raw)
            zi = zipfile.ZipInfo(filename=info.filename, date_time=FIXED_ZIP_DT)
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.create_system = 0
            zi.external_attr = 0
            zout.writestr(zi, raw)


def main():
    sdk_dir = find_sdk_dir()
    # Prefer build-tools 34.x if present (includes classic aapt), else latest build-tools with aapt/aapt2
    bt_candidates = sorted(glob.glob(os.path.join(sdk_dir, "build-tools", "*")), reverse=True)
    build_tools = None
    for cand in bt_candidates:
        if os.path.isfile(os.path.join(cand, "aapt.exe" if IS_WIN else "aapt")):
            build_tools = cand
            break
    if not build_tools:
        build_tools = find_latest_subdir(os.path.join(sdk_dir, "build-tools"))
    platform_dir = find_latest_subdir(os.path.join(sdk_dir, "platforms"), prefix="android-")
    android_jar = os.path.join(platform_dir, "android.jar")

    javac = find_java_tool("javac")
    keytool = find_java_tool("keytool")
    d8 = find_tool(build_tools, "d8")
    aapt = find_tool(build_tools, "aapt")
    zipalign = find_tool(build_tools, "zipalign")
    apksigner = find_tool(build_tools, "apksigner")

    api_jar = os.path.join(LIBS_DIR, "libxposed-api-102.0.0.jar")
    service_jar = os.path.join(LIBS_DIR, "libxposed-service-102.0.0.jar")
    interface_jar = os.path.join(LIBS_DIR, "libxposed-interface-102.0.0.jar")
    for jp in (api_jar, service_jar, interface_jar):
        if not os.path.isfile(jp):
            raise RuntimeError(f"Missing libxposed library jar: {jp}")

    required_assets = ("zh_cn_strings.json", "zh_cn_plurals.json", "zh_cn_dynamic.json")
    for req_asset in required_assets:
        ap = os.path.join(ASSETS_DIR, req_asset)
        if not os.path.isfile(ap):
            raise RuntimeError(f"Missing asset: {ap}")

    if os.path.exists(BUILD_DIR):
        shutil.rmtree(BUILD_DIR)
    os.makedirs(CLASSES_DIR, exist_ok=True)
    os.makedirs(BIN_DIR, exist_ok=True)

    java_files = []
    for root, dirs, files in os.walk(SRC_DIR):
        dirs.sort()
        for f in sorted(files):
            if f.endswith(".java"):
                java_files.append(os.path.join(root, f))
    print(f"[1] Compiling {len(java_files)} Java source file(s) against libxposed API 102.0.0...")

    compile_cp = os.pathsep.join([android_jar, api_jar, service_jar, interface_jar])
    res = subprocess.run(
        [javac, "-Xlint:all,-classfile", "-Werror", "-encoding", "UTF-8",
         "-cp", compile_cp, "-d", CLASSES_DIR] + java_files,
        capture_output=True, text=True, encoding="utf-8", errors="replace"
    )
    if res.returncode != 0:
        print("javac failed:\n", res.stderr)
        sys.exit(1)

    print("[2] Converting classes + libxposed-service-102.0.0 to DEX with D8...")
    class_files = []
    for root, dirs, files in os.walk(CLASSES_DIR):
        dirs.sort()
        for f in sorted(files):
            if f.endswith(".class"):
                class_files.append(os.path.join(root, f))

    stage_dir = tempfile.mkdtemp(prefix="antigravity_mobile_zh_stage_")
    try:
        shutil.copy2(os.path.join(MODULE_DIR, "AndroidManifest.xml"), os.path.join(stage_dir, "AndroidManifest.xml"))
        shutil.copytree(os.path.join(MODULE_DIR, "res"), os.path.join(stage_dir, "res"))

        stage_api_jar = os.path.join(stage_dir, "api-102.jar")
        stage_svc_jar = os.path.join(stage_dir, "service-102.jar")
        stage_ifc_jar = os.path.join(stage_dir, "interface-102.jar")
        stage_mod_jar = os.path.join(stage_dir, "module-classes.jar")
        sanitize_jar_for_d8(api_jar, stage_api_jar)
        sanitize_jar_for_d8(service_jar, stage_svc_jar)
        sanitize_jar_for_d8(interface_jar, stage_ifc_jar)
        with zipfile.ZipFile(stage_mod_jar, "w", zipfile.ZIP_DEFLATED) as zmod:
            for cf in sorted(class_files):
                rel = os.path.relpath(cf, CLASSES_DIR).replace("\\", "/")
                zi = zipfile.ZipInfo(filename=rel, date_time=FIXED_ZIP_DT)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.create_system = 0
                zi.external_attr = 0
                zmod.writestr(zi, open(cf, "rb").read())

        res = subprocess.run(
            [d8, "--output", stage_dir, "--min-api", "26",
             "--lib", android_jar,
             "--classpath", stage_api_jar,
             stage_svc_jar, stage_ifc_jar, stage_mod_jar],
            capture_output=True, text=True, encoding="utf-8", errors="replace"
        )
        if res.returncode != 0:
            print("d8 failed:\n", res.stderr)
            sys.exit(1)
        dex_file = os.path.join(stage_dir, "classes.dex")
        print(f"    DEX created ({os.path.getsize(dex_file)} bytes).")

        print("[3] Packaging resources, assets, manifest & META-INF/xposed (API 102)...")
        raw_aapt_apk = os.path.join(stage_dir, "raw_aapt.apk")
        res = subprocess.run([
            aapt, "package", "-f",
            "-M", os.path.join(stage_dir, "AndroidManifest.xml"),
            "-S", os.path.join(stage_dir, "res"),
            "-I", android_jar,
            "-F", raw_aapt_apk
        ], capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            print("aapt failed:\n", res.stderr)
            sys.exit(1)

        module_prop = (
            "minApiVersion=102\n"
            "targetApiVersion=102\n"
            "staticScope=false\n"
            "exceptionMode=protective\n"
            "autoHotReload=true\n"
        ).encode("utf-8")
        java_init_list = b"com.antigravity.mobilezh.AntigravityMobileZhModule\n"
        scope_list = b"com.google.android.apps.antigravity\n"

        meta_xposed_dir = os.path.join(MODULE_DIR, "META-INF", "xposed")
        os.makedirs(meta_xposed_dir, exist_ok=True)
        open(os.path.join(meta_xposed_dir, "module.prop"), "wb").write(module_prop)
        open(os.path.join(meta_xposed_dir, "java_init.list"), "wb").write(java_init_list)
        open(os.path.join(meta_xposed_dir, "scope.list"), "wb").write(scope_list)

        extra_entries = [
            ("classes.dex", open(dex_file, "rb").read()),
            ("META-INF/xposed/module.prop", module_prop),
            ("META-INF/xposed/java_init.list", java_init_list),
            ("META-INF/xposed/scope.list", scope_list),
        ]
        for req_asset in required_assets:
            extra_entries.append((f"assets/{req_asset}", open(os.path.join(ASSETS_DIR, req_asset), "rb").read()))

        unsigned_apk = os.path.join(stage_dir, "unsigned.apk")
        with zipfile.ZipFile(raw_aapt_apk, "r") as zin, zipfile.ZipFile(unsigned_apk, "w") as zout:
            for orig_info in sorted(zin.infolist(), key=lambda item: item.filename):
                data = zin.read(orig_info.filename)
                zi = zipfile.ZipInfo(filename=orig_info.filename, date_time=FIXED_ZIP_DT)
                zi.compress_type = orig_info.compress_type
                zi.create_system = 0
                zi.external_attr = 0
                zi.extra = b""
                zout.writestr(zi, data)
            for arcname, payload in extra_entries:
                zi = zipfile.ZipInfo(filename=arcname, date_time=FIXED_ZIP_DT)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.create_system = 0
                zi.external_attr = 0
                zi.extra = b""
                zout.writestr(zi, payload)

        print("[4] Aligning & signing APK...")
        aligned_apk = os.path.join(stage_dir, "aligned.apk")
        res = subprocess.run([zipalign, "-f", "-p", "4", unsigned_apk, aligned_apk],
                             capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            print("zipalign failed:\n", res.stderr)
            sys.exit(1)

        keystore = os.path.join(stage_dir, "debug.keystore")
        local_ks = os.path.join(MODULE_DIR, "debug.keystore")
        if not os.path.exists(local_ks):
            subprocess.run([
                keytool, "-genkeypair", "-v",
                "-keystore", keystore,
                "-alias", "androiddebugkey",
                "-keypass", "android",
                "-storepass", "android",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "10000",
                "-dname", "CN=AntigravityMobileZh,O=AntigravityCommunity,C=CN"
            ], check=True, capture_output=True)
            shutil.copy2(keystore, local_ks)
        else:
            shutil.copy2(local_ks, keystore)

        signed_stage = os.path.join(stage_dir, APK_NAME)
        res = subprocess.run([
            apksigner, "sign",
            "--ks", keystore,
            "--ks-pass", "pass:android",
            "--ks-key-alias", "androiddebugkey",
            "--key-pass", "pass:android",
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            "--out", signed_stage,
            aligned_apk
        ], capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            print("apksigner failed:\n", res.stderr)
            sys.exit(1)

        ver = subprocess.run([apksigner, "verify", "--verbose", signed_stage],
                             capture_output=True, text=True, encoding="utf-8", errors="replace")
        if ver.returncode != 0:
            print("apksigner verify failed:\n", ver.stderr)
            sys.exit(1)

        final_apk = os.path.join(BIN_DIR, APK_NAME)
        shutil.copy2(signed_stage, final_apk)
        print(f"[5] SUCCESS! Signed & verified API 102 APK: {final_apk} ({os.path.getsize(final_apk)} bytes)")
    finally:
        shutil.rmtree(stage_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
