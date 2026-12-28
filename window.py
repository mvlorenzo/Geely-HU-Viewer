"""Live view and mouse control of the Android 4.3 head unit, in a window on the PC.

    python window.py                 the connected head unit
    python window.py -s SERIAL       one of several devices
    python window.py --width 1920    sharper picture, but Android Auto and CarPlay stutter
    python window.py --no-window     print the address instead of opening a window

Needs adb and Edge or Chrome. Rebuilding the helper also needs a JDK and the Android SDK.
"""
import argparse
import http.server
import json
import os
import pathlib
import queue
import re
import secrets
import socket
import struct
import subprocess
import threading
import time
import urllib.parse
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
BUILD = HERE / "build"
SDK = pathlib.Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
JAR = "/data/local/tmp/head-unit-window.jar"
SOCKET = "coolplay-head-unit-window"
NO_CONSOLE = getattr(subprocess, "CREATE_NO_WINDOW", 0)
KEY, DELTA, PICTURE, STATUS, REPLACED = 1, 2, 3, 4, 5
ACTIONS = {"down": 0, "up": 1, "move": 2, "cancel": 3}
KEYS = {"back": 4, "home": 3}


def run(*cmd, **kw):
    return subprocess.run([str(c) for c in cmd], capture_output=True, text=True,
                          creationflags=NO_CONSOLE, **kw)


def build():
    source = HERE / "src/HeadUnitMirror.java"
    jar = BUILD / "head-unit-window.jar"
    if jar.exists() and jar.stat().st_mtime > source.stat().st_mtime:
        return jar
    classes = BUILD / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    android = SDK / "platforms/android-18/android.jar"
    for cmd in (["javac", "-nowarn", "-source", "8", "-target", "8", "-bootclasspath", android, "-d", classes, source],
                None):
        if cmd is None:
            cmd = ["java", "-cp", SDK / "build-tools/34.0.0/lib/d8.jar", "com.android.tools.r8.D8",
                   "--min-api", "18", "--lib", android, "--output", BUILD, *classes.glob("*.class")]
        done = run(*cmd)
        if done.returncode:
            raise SystemExit(done.stdout + done.stderr)
    with zipfile.ZipFile(jar, "w") as z:
        z.write(BUILD / "classes.dex", "classes.dex")
    return jar


def video_size(screen, width):
    """The screen's shape at the wanted width, in the encoder's blocks of 16. Never enlarged."""
    if width >= screen[0]:
        return screen
    return [max(16, round(n * width / screen[0] / 16) * 16) for n in screen]


def no_reordering(data):
    """Say in the H.264 header that pictures come in order.

    The car leaves this out, and the browser then holds back six pictures (200 ms) to be safe.
    """
    start = data.find(b"\0\0\1", 0, 8) + 3
    if start < 3 or data[start] & 31 != 7:
        return data
    end = data.find(b"\0\0\1", start)
    end = len(data) if end < 0 else end
    sps = data[start:end].rstrip(b"\0")
    bits = "".join(f"{b:08b}" for b in sps.replace(b"\0\0\3", b"\0\0")).rstrip("0")[:-1]
    if bits[-1] != "0":
        return data  # it has the optional part already
    # Optional part: eight absent fields, then limits with 0 reordered and 1 kept picture.
    bits = bits[:-1] + "1" + "00000000" + "1" + "1" + "1" + "1" + "0001011" * 2 + "1" + "010" + "1"
    bits += "0" * (-len(bits) % 8)
    raw = int(bits, 2).to_bytes(len(bits) // 8, "big")
    out = bytearray()
    for b in raw:
        if b <= 3 and out[-2:] == b"\0\0":
            out.append(3)
        out.append(b)
    return data[:start] + bytes(out) + (b"\0" if end < len(data) else b"") + data[end:]


class Car:
    """Keeps the connection to the head unit, and starts it again when it breaks."""

    def __init__(self, serial, bitrate, width):
        self.serial, self.bitrate, self.width = serial, bitrate, width
        self.viewer = None  # queue of the page being shown
        self.status = "Looking for the head unit"
        self.size = [1920, 720]
        self.sock = None
        self.lock = threading.Lock()
        self.closing = threading.Event()

    # ---- To the page ----

    def show(self, kind, data, captured=0.0):
        q = self.viewer
        if q is None:
            return
        if q.waiting_for_key and kind == DELTA:
            return
        try:
            q.put_nowait(struct.pack(">Bdi", kind, captured, len(data)) + data)
            if kind == KEY:
                q.waiting_for_key = False
        except queue.Full:
            q.waiting_for_key = True

    def say(self, text):
        self.status = text
        self.show(STATUS, self.status_json())

    def status_json(self):
        return json.dumps({"text": self.status, "size": self.size}).encode()

    def attach(self):
        q = queue.Queue(90)
        q.waiting_for_key = True
        self.viewer = q
        self.show(STATUS, self.status_json())
        return q

    # ---- From the page ----

    def send(self, data):
        with self.lock:
            if self.sock:
                try:
                    self.sock.sendall(data)
                except OSError:
                    pass  # the reading side notices and reconnects

    def input(self, events):
        for e in events:
            if "key" in e:
                self.send(b"k" + struct.pack(">i", KEYS[e["key"]]))
            else:
                self.send(b"t" + struct.pack(">bff", ACTIONS[e["touch"]], float(e["x"]), float(e["y"])))

    # ---- The head unit ----

    def find(self):
        listed = [x.split("\t") for x in run("adb", "devices").stdout.splitlines() if "\t" in x]
        ready = [s for s, state in listed if state == "device"]
        if self.serial:
            return self.serial if self.serial in ready else None
        real = [s for s in ready if not s.startswith("emulator-")]
        if len(real) > 1:
            self.say("Several devices are connected. Start again with -s and one of: " + ", ".join(real))
            return None
        return real[0] if real else None

    def keep_connected(self):
        while not self.closing.is_set():
            serial = self.find()
            if serial is None:
                if not self.status.startswith("Several"):
                    self.say("Waiting for the head unit to connect")
            else:
                try:
                    self.session(serial)
                except (OSError, ValueError, struct.error) as e:
                    print("session:", e)
                if not self.closing.is_set():
                    self.say("Connection lost, trying again")
            self.closing.wait(2)

    def session(self, serial):
        self.say("Connecting")
        adb = ("adb", "-s", serial)
        found = re.search(r"cur=(\d+)x(\d+)", run(*adb, "shell", "dumpsys window").stdout)
        if not found:
            raise ValueError("could not read the screen size")
        self.size = [int(found[1]), int(found[2])]
        pushed = run(*adb, "push", BUILD / "head-unit-window.jar", JAR)
        if pushed.returncode:
            raise ValueError(pushed.stderr)
        video = video_size(self.size, self.width)
        # The shell user cannot write the system's dalvik-cache, so use our own.
        helper = subprocess.Popen(
            [*adb, "shell", f"mkdir -p /data/local/tmp/dalvik-cache; ANDROID_DATA=/data/local/tmp CLASSPATH={JAR} "
             f"exec app_process /system/bin HeadUnitMirror {self.size[0]} {self.size[1]} {self.bitrate} "
             f"{video[0]} {video[1]}"],
            stdout=subprocess.PIPE, stdin=subprocess.DEVNULL, text=True, creationflags=NO_CONSOLE)
        port = None
        try:
            for line in helper.stdout:
                print("car:", line.strip())
                if "listening" in line:
                    break
            else:
                raise ValueError("the helper did not start")
            threading.Thread(target=lambda: [print("car:", x.strip()) for x in helper.stdout], daemon=True).start()
            with socket.socket() as s:
                s.bind(("127.0.0.1", 0))
                port = s.getsockname()[1]
            if run(*adb, "forward", f"tcp:{port}", f"localabstract:{SOCKET}").returncode:
                raise ValueError("adb forward failed")
            with socket.create_connection(("127.0.0.1", port), 5) as sock:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                self.stream(sock)
        finally:
            with self.lock:
                self.sock = None
            if port:
                run(*adb, "forward", "--remove", f"tcp:{port}")
            try:
                helper.wait(6)  # it leaves by itself once the connection is closed
            except subprocess.TimeoutExpired:
                helper.kill()

    def stream(self, sock):
        # Head unit clock minus PC clock, from the quickest of 20 round trips.
        best = None
        for _ in range(20):
            t0 = time.perf_counter_ns()
            sock.sendall(b"p")
            car = struct.unpack(">q", self.recv(sock, 8))[0]
            t1 = time.perf_counter_ns()
            if best is None or t1 - t0 < best[0]:
                best = (t1 - t0, car - (t0 + t1) // 2)
        epoch = time.time() * 1000 - time.perf_counter_ns() / 1e6  # to the clock the page uses
        sock.sendall(b"s")
        with self.lock:
            self.sock = sock
        done = threading.Event()

        def still_here():
            while not done.wait(1):
                self.send(b"b")
        threading.Thread(target=still_here, daemon=True).start()
        self.say("")
        setup = b""
        try:
            while not self.closing.is_set():
                captured, flags, length = struct.unpack(">qii", self.recv(sock, 16))
                data = no_reordering(self.recv(sock, length))
                at = (captured - best[1]) / 1e6 + epoch
                if flags & 0x200:
                    self.show(PICTURE, data, at)
                elif flags & 2:
                    setup = data
                else:
                    start = data.find(b"\0\0\1", 0, 8)
                    unit = data[start + 3] & 31
                    if unit == 5:
                        data = setup + data
                    self.show(KEY if unit in (5, 7) else DELTA, data, at)
        finally:
            done.set()

    @staticmethod
    def recv(sock, n):
        data = bytearray()
        while len(data) < n:
            part = sock.recv(n - len(data))
            if not part:
                raise OSError("the head unit closed the connection")
            data += part
        return bytes(data)


def serve(car, token):
    class Page(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        disable_nagle_algorithm = True

        def log_message(self, *args):
            pass

        def allowed(self):
            # The address controls the car's screen, so other web pages must not be able to use it.
            url = urllib.parse.urlparse(self.path)
            given = urllib.parse.parse_qs(url.query).get("t", [""])[0]
            if secrets.compare_digest(given.encode(), token.encode()) \
                    and self.headers.get("Host") == f"127.0.0.1:{self.server.server_port}":
                return url.path
            self.reply(403, b"")

        def reply(self, code, body, kind="text/plain"):
            self.send_response(code)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            path = self.allowed()
            if path == "/":
                self.reply(200, (HERE / "window.html").read_bytes(), "text/html; charset=utf-8")
            elif path == "/video":
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.end_headers()
                q = car.attach()
                try:
                    while car.viewer is q:
                        try:
                            self.wfile.write(q.get(timeout=1))
                        except queue.Empty:
                            self.wfile.write(struct.pack(">Bdi", 0, 0, 0))  # notices a closed page
                    self.wfile.write(struct.pack(">Bdi", REPLACED, 0, 0))
                except OSError:
                    pass
                if car.viewer is q:
                    car.viewer = None
                    car.input([{"touch": "cancel", "x": 0, "y": 0}])
                self.close_connection = True
            elif path:
                self.reply(404, b"")

        def do_POST(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            if self.allowed() == "/input":
                try:
                    car.input(json.loads(body))
                except (ValueError, KeyError, TypeError):
                    self.reply(400, b"")
                    return
                self.reply(204, b"")

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Page)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return f"http://127.0.0.1:{server.server_port}/?t={token}"


def open_window(url):
    for base in ("ProgramFiles(x86)", "ProgramFiles"):
        for name in ("Microsoft/Edge/Application/msedge.exe", "Google/Chrome/Application/chrome.exe"):
            exe = pathlib.Path(os.environ.get(base, "")) / name
            if exe.exists():
                # A profile of its own keeps this apart from the user's normal browser.
                return subprocess.Popen([str(exe), f"--app={url}", f"--user-data-dir={BUILD / 'browser'}",
                                         "--window-size=1460,650", "--no-first-run", "--disable-extensions"])
    raise SystemExit("Edge or Chrome is needed to show the window")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-s", "--serial")
    ap.add_argument("--bitrate", type=int, default=4_000_000)
    # The car's video chip also decodes Android Auto and CarPlay. Sending all 1920 pixels
    # took so much of it that Android Auto fell from about 40 pictures a second to about 9.
    ap.add_argument("--width", type=int, default=1280, help="width of the picture sent to the PC")
    ap.add_argument("--no-window", action="store_true")
    a = ap.parse_args()
    build()
    car = Car(a.serial, a.bitrate, a.width)
    url = serve(car, secrets.token_urlsafe(16))
    link = threading.Thread(target=car.keep_connected)
    link.start()
    try:
        if a.no_window:
            print(url, flush=True)
        else:
            open_window(url)
        # Closing the window ends everything, on the head unit too. A reload is back well within 5 s.
        shown, gone = False, time.monotonic()
        while a.no_window or time.monotonic() - gone < (5 if shown else 60):
            if car.viewer is not None:
                shown, gone = True, time.monotonic()
            time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        car.closing.set()
        link.join(15)


main()
