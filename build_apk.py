"""
SazehVPN - Automatic APK Builder
Downloads JDK 17 + Android SDK + Gradle and builds the APK.
Run: python build_apk.py
"""

import os
import sys
import zipfile
import subprocess
import urllib.request
import shutil
from pathlib import Path

ROOT    = Path(__file__).parent
BUILD_DIR = ROOT / "_build_tools"
JDK_DIR   = BUILD_DIR / "jdk17"
SDK_DIR   = BUILD_DIR / "android-sdk"
GRADLE_DIR = BUILD_DIR / "gradle"

IS_WIN = sys.platform == "win32"

# ── Download URLs ─────────────────────────────────────────────────────────────

JDK_URL_WIN = (
    "https://github.com/adoptium/temurin17-binaries/releases/download/"
    "jdk-17.0.11%2B9/OpenJDK17U-jdk_x64_windows_hotspot_17.0.11_9.zip"
)
JDK_URL_LIN = (
    "https://github.com/adoptium/temurin17-binaries/releases/download/"
    "jdk-17.0.11%2B9/OpenJDK17U-jdk_x64_linux_hotspot_17.0.11_9.tar.gz"
)
SDK_TOOLS_WIN = (
    "https://dl.google.com/android/repository/"
    "commandlinetools-win-11076708_latest.zip"
)
SDK_TOOLS_LIN = (
    "https://dl.google.com/android/repository/"
    "commandlinetools-linux-11076708_latest.zip"
)
GRADLE_URL = (
    "https://services.gradle.org/distributions/gradle-8.7-bin.zip"
)
WRAPPER_JAR_URL = (
    "https://github.com/gradle/gradle/raw/v8.7.0/"
    "gradle/wrapper/gradle-wrapper.jar"
)

# ── Helpers ───────────────────────────────────────────────────────────────────

def log(msg): print(f"\n{'='*60}\n  {msg}\n{'='*60}")
def run(*args, **kw): subprocess.check_call(list(args), **kw)

def download(url: str, dest: Path, label: str):
    if dest.exists():
        print(f"  [skip] {label} already downloaded.")
        return
    print(f"  Downloading {label} …")
    dest.parent.mkdir(parents=True, exist_ok=True)
    urllib.request.urlretrieve(url, dest,
        reporthook=lambda b, bs, t: print(
            f"  {min(100, int(b*bs*100/t if t>0 else 0)):3d}%", end="\r"))
    print(f"  Downloaded → {dest.name}")

def unzip(src: Path, dest: Path):
    dest.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(src) as z:
        z.extractall(dest)

def find_executable(name: str, search: Path) -> Path:
    ext = ".bat" if IS_WIN else ""
    for p in search.rglob(name + ext):
        if p.is_file():
            return p
    raise FileNotFoundError(f"Cannot find {name} under {search}")

# ── Step 1 — JDK ──────────────────────────────────────────────────────────────

def setup_jdk() -> Path:
    log("Step 1/4  —  JDK 17")
    if IS_WIN:
        archive = BUILD_DIR / "jdk17.zip"
        download(JDK_URL_WIN, archive, "JDK 17 (Windows)")
        if not JDK_DIR.exists():
            print("  Extracting JDK …")
            unzip(archive, JDK_DIR)
    else:
        import tarfile
        archive = BUILD_DIR / "jdk17.tar.gz"
        download(JDK_URL_LIN, archive, "JDK 17 (Linux)")
        if not JDK_DIR.exists():
            print("  Extracting JDK …")
            JDK_DIR.mkdir(parents=True, exist_ok=True)
            with tarfile.open(archive) as t:
                t.extractall(JDK_DIR)

    java_bin = find_executable("java", JDK_DIR)
    print(f"  Java: {java_bin}")
    return java_bin.parent

# ── Step 2 — Android SDK ──────────────────────────────────────────────────────

def setup_android_sdk(java_bin: Path) -> Path:
    log("Step 2/4  —  Android SDK + Build Tools")
    archive = BUILD_DIR / "cmdline-tools.zip"
    url = SDK_TOOLS_WIN if IS_WIN else SDK_TOOLS_LIN
    download(url, archive, "Android Command-Line Tools")

    cmdline = SDK_DIR / "cmdline-tools" / "latest"
    if not cmdline.exists():
        print("  Extracting SDK tools …")
        tmp = BUILD_DIR / "_sdk_tmp"
        unzip(archive, tmp)
        # The zip puts files in "cmdline-tools/" folder
        extracted = tmp / "cmdline-tools"
        cmdline.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(extracted), str(cmdline))
        shutil.rmtree(tmp, ignore_errors=True)

    sdkmgr = find_executable("sdkmanager", cmdline)
    env = os.environ.copy()
    env["JAVA_HOME"] = str(java_bin.parent)
    env["ANDROID_SDK_ROOT"] = str(SDK_DIR)
    env["ANDROID_HOME"] = str(SDK_DIR)

    pkgs = [
        "platform-tools",
        "platforms;android-34",
        "build-tools;34.0.0",
    ]
    for pkg in pkgs:
        marker = SDK_DIR / "_installed" / pkg.replace(";", "_")
        if marker.exists():
            print(f"  [skip] {pkg} already installed.")
            continue
        print(f"  Installing {pkg} …")
        proc = subprocess.Popen(
            [str(sdkmgr), "--sdk_root=" + str(SDK_DIR), pkg],
            stdin=subprocess.PIPE, env=env,
        )
        proc.communicate(input=b"y\n")
        marker.parent.mkdir(parents=True, exist_ok=True)
        marker.touch()

    return SDK_DIR

# ── Step 3 — Gradle wrapper JAR ───────────────────────────────────────────────

def setup_gradle_wrapper():
    log("Step 3/4  —  Gradle Wrapper JAR")
    jar = ROOT / "gradle" / "wrapper" / "gradle-wrapper.jar"
    if jar.exists():
        print("  [skip] gradle-wrapper.jar already present.")
        return
    download(WRAPPER_JAR_URL, jar, "gradle-wrapper.jar")

# ── Step 4 — Build APK ────────────────────────────────────────────────────────

def build_apk(java_bin: Path, sdk_dir: Path):
    log("Step 4/4  —  Building APK")

    env = os.environ.copy()
    env["JAVA_HOME"]        = str(java_bin.parent)
    env["ANDROID_SDK_ROOT"] = str(sdk_dir)
    env["ANDROID_HOME"]     = str(sdk_dir)

    gradlew = ROOT / ("gradlew.bat" if IS_WIN else "gradlew")
    if not IS_WIN:
        gradlew.chmod(0o755)

    print("  Running: gradlew assembleDebug …")
    run(str(gradlew), "assembleDebug", cwd=str(ROOT), env=env)

    apk = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    if apk.exists():
        dest = ROOT / "SazehVPN-debug.apk"
        shutil.copy(apk, dest)
        size_mb = dest.stat().st_size / 1024 / 1024
        log(f"SUCCESS!  APK ready: {dest.name}  ({size_mb:.1f} MB)")
        return dest
    else:
        print("  ERROR: APK not found after build.")
        return None

# ── Main ──────────────────────────────────────────────────────────────────────

def main():
    print("\n  SazehVPN APK Builder")
    print("  ========================")
    print(f"  Platform : {'Windows' if IS_WIN else 'Linux/macOS'}")
    print(f"  Build dir: {BUILD_DIR}")
    BUILD_DIR.mkdir(exist_ok=True)

    java_bin  = setup_jdk()
    sdk_dir   = setup_android_sdk(java_bin)
    setup_gradle_wrapper()
    apk_path  = build_apk(java_bin, sdk_dir)

    if apk_path:
        print(f"\n  Install on device:")
        print(f"  adb install {apk_path.name}")
        print(f"\n  Or copy to phone manually and tap to install.\n")
    else:
        sys.exit(1)

if __name__ == "__main__":
    main()
