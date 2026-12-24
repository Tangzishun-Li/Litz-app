"""Opt-in Windows quick checks for a trusted Litz checkout. Never signs a release."""
import argparse
from contextlib import contextmanager
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
COMPILE = ("compileDebugKotlin", "compileDebugAndroidTestKotlin")
TASKS = {
    "compile": COMPILE,
    "fast": (*COMPILE, "testDebugUnitTest"),
    "packages": ("testDebugUnitTest", "assembleDebug", "assembleDebugAndroidTest"),
    "full": ("testDebugUnitTest", "assembleDebug", "assembleDebugAndroidTest",
             "assembleRelease", "lintRelease"),
}


def java_home():
    candidates = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]))
    if shutil.which("javac"):
        candidates.append(Path(shutil.which("javac")).resolve().parent.parent)
    candidates.extend(sorted((Path.home() / ".gradle/jdks").glob("*")))
    for path in candidates:
        release = path / "release"
        if (release.is_file() and (path / "bin/javac.exe").is_file()
                and re.search(r'^JAVA_VERSION="21[."]', release.read_text("utf8"), re.M)):
            return path
    raise RuntimeError("JDK 21 required. Set JAVA_HOME for this process.")


def sdk_home():
    options = [Path(os.environ[k]) for k in ("ANDROID_HOME", "ANDROID_SDK_ROOT")
               if os.environ.get(k)]
    options.append(Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk")
    for root in options:
        if all((root / f).is_file() for f in
               ("platforms/android-37.0/android.jar", "build-tools/36.0.0/aapt.exe")):
            return root
    raise RuntimeError("Install Android platform 37.0 and Build Tools 36.0.0.")


def environment(state):
    java, sdk = java_home(), sdk_home()
    # In particular do not inherit migration, hosted-fixture or signing overrides.
    keep = set(("SYSTEMROOT TEMP TMP COMSPEC PATH PATHEXT USERPROFILE LOCALAPPDATA HOMEDRIVE "
                "HOMEPATH APPDATA WINDIR PROGRAMFILES PROGRAMDATA NUMBER_OF_PROCESSORS "
                "PROCESSOR_ARCHITECTURE USERNAME COMPUTERNAME").split())
    env = {k: v for k, v in os.environ.items() if k.upper() in keep}
    user = state / "android-user"
    user.mkdir(parents=True, exist_ok=True)
    env.update(JAVA_HOME=str(java), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk),
               PATH=str(java / "bin") + os.pathsep + env["PATH"], ANDROID_USER_HOME=str(user))
    for base in (Path.home() / ".gradle", ROOT):
        props = base / "gradle.properties"
        if props.exists() and re.search(r"(?im)^\s*(?:litzMigration|litzHostedFixture)\b",
                                        props.read_text("utf8", errors="replace")):
            raise RuntimeError("Please use a checkout without migration or hosted fixture settings.")
    return env


def commands(mode, online=False):
    args = ["gradlew.bat", "--console=plain", "--max-workers=4",
            "-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8",
            "-Pkotlin.compiler.execution.strategy=in-process"]
    if not online:
        args.append("--offline")
    return args + [":app:" + task for task in TASKS[mode]]


def wrapper_cached():
    # Gradle locates its distribution by a base-36 cache key of the exact URL.
    props = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text("utf8")
    url = re.search(r"^distributionUrl=(.+)$", props, re.M)
    if not url:
        return False
    uri = url[1].strip().replace(r"\:", ":")
    match = re.fullmatch(r"https://services\.gradle\.org/distributions/(gradle-[\d.]+)-bin\.zip", uri)
    if not match:
        return False
    n = int(hashlib.md5(uri.encode(), usedforsecurity=False).hexdigest(), 16)
    key = ""
    while n:
        n, digit = divmod(n, 36)
        key = "0123456789abcdefghijklmnopqrstuvwxyz"[digit] + key
    dist = match[1] + "-bin"
    cache = Path.home() / ".gradle/wrapper/dists" / dist / key
    return ((cache / (dist + ".zip.ok")).is_file()
            and (cache / match[1] / "bin/gradle.bat").is_file())


def cpu_sample():
    ticks = [ctypes.c_uint64() for _ in range(3)]
    if not ctypes.windll.kernel32.GetSystemTimes(*(ctypes.byref(t) for t in ticks)):
        raise RuntimeError("Could not query system load")
    idle, kernel, user = (t.value for t in ticks)
    return idle, kernel + user


def room():
    # Admission control, not a limit on total process memory.
    class Memory(ctypes.Structure):
        _fields_ = [("length", ctypes.c_uint32), ("load", ctypes.c_uint32),
                    ("total", ctypes.c_uint64), ("available", ctypes.c_uint64),
                    ("rest", ctypes.c_uint64 * 5)]
    mem = Memory()
    mem.length = ctypes.sizeof(mem)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(mem)):
        raise RuntimeError("Could not query free memory")
    if mem.available < 3 * 1024**3:
        return False
    idle, total = cpu_sample()
    time.sleep(0.5)
    idle2, total2 = cpu_sample()
    return total2 > total and idle2 - idle >= 0.15 * (total2 - total)


@contextmanager
def slot(state, wait, available=room):
    import msvcrt
    until = time.monotonic() + wait
    with (state / "android.lock").open("a+b") as token:
        while True:
            if available():
                token.seek(0)
                try:
                    msvcrt.locking(token.fileno(), msvcrt.LK_NBLCK, 1)
                except OSError:
                    pass
                else:
                    break
            if time.monotonic() >= until:
                raise TimeoutError("Build slot, CPU or memory busy. No result, try later.")
            time.sleep(min(3, max(0, until-time.monotonic())))
        try:
            if (state / "android.running").exists():
                raise RuntimeError("Interrupted build. Verify that its Gradle work has ended "
                                   "before clearing the android.running marker. See README.md.")
            yield
        finally:
            token.seek(0)
            msvcrt.locking(token.fileno(), msvcrt.LK_UNLCK, 1)


def run_build(state, head, args, env):
    # A parent process can be killed independently of its Gradle client. Leave
    # a durable interlock on interruption, not a lease that expires mid-build.
    marker = state / "android.running"
    with marker.open("x", encoding="ascii") as stream:
        json.dump(dict(launcher=os.getpid(), head=head, started=int(time.time())), stream)
        stream.flush()
        os.fsync(stream.fileno())
    rc = subprocess.run([str(ROOT / args[0]), *args[1:]], cwd=ROOT, env=env,
                        stdin=subprocess.DEVNULL, stdout=sys.stdout, stderr=subprocess.STDOUT,
                        creationflags=subprocess.CREATE_NO_WINDOW |
                        subprocess.BELOW_NORMAL_PRIORITY_CLASS).returncode
    if rc in (0, 1):  # normal Gradle success or reported failure
        marker.unlink()
    return rc


def inputs():
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT)
    head = git("rev-parse", "HEAD").decode().strip()
    # Ignored Android inputs can participate in Gradle even though Git omits
    # them. Fail closed without reading private/ignored files or listing them.
    paths = ("app/src", "gradle", "app/build.gradle.kts", "build.gradle.kts",
             "settings.gradle.kts", "gradle.properties", "gradlew.bat")
    if (git("ls-files", "--others", "--ignored", "--exclude-standard", "-z", "--", *paths)
            or any((ROOT / p).exists() for p in
                   ("local.properties", "app/local.properties", "buildSrc", "build-logic"))):
        raise RuntimeError("Untracked ignored inputs or local build overrides. Use an isolated checkout.")
    h = hashlib.sha256()
    names = git("ls-files", "--cached", "--others", "--exclude-standard", "-z",
                "--", *paths)
    for name in sorted(set(names.split(b"\0")) - {b""}):
        f = ROOT / name.decode("utf8")
        if f.is_symlink() or not f.resolve().is_relative_to(ROOT.resolve()):
            raise RuntimeError("Check symlink before using local validation")
        h.update(name + b"\0")
        h.update(hashlib.sha256(f.read_bytes()).digest() if f.is_file() else b"missing")
    return head, h.hexdigest()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode", choices=TASKS)
    p.add_argument("--online", action="store_true", help="Allow Gradle dependency resolution")
    p.add_argument("--wait", type=int, default=900, help="Seconds to wait for the build slot")
    p.add_argument("--plan", action="store_true", help="Only print the proposed Gradle tasks")
    opt = p.parse_args()
    args = commands(opt.mode, opt.online)
    if opt.plan:
        print(subprocess.list2cmdline(args))
        return 0
    if sys.platform != "win32":
        p.error("Local execution requires Windows")
    if not opt.online and not wrapper_cached():
        raise RuntimeError("Gradle wrapper cache missing. Prime the trusted checkout with --online.")
    state = Path(os.environ["LOCALAPPDATA"]) / "LitzDevCheck"
    state.mkdir(parents=True, exist_ok=True)
    env = environment(state)
    requested = inputs()
    print("Queued", opt.mode, requested[0][:12], flush=True)
    queued = time.monotonic()
    with slot(state, opt.wait):
        if requested != inputs():
            raise RuntimeError("Checkout changed while queued. Run again.")
        start = time.monotonic()
        rc = run_build(state, requested[0], args, env)
        end = time.monotonic()
        changed = requested != inputs()
        record = dict(head=requested[0], source=requested[1], tasks=TASKS[opt.mode],
                      online=opt.online, started=int(time.time()-(end-start)), gradleExit=rc,
                      elapsed=round(end-start, 2), queued=round(start-queued, 2),
                      changedDuringBuild=changed, passed=rc == 0 and not changed)
        report = state / ("run-" + str(time.time_ns()) + ".json")
        report.write_text(json.dumps(record, indent=2), encoding="utf8")
        print(json.dumps(record), flush=True)
        return 0 if record["passed"] else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RuntimeError, OSError, subprocess.CalledProcessError) as exc:
        print("Local verification unavailable:", exc, file=sys.stderr)
        sys.exit(2)
