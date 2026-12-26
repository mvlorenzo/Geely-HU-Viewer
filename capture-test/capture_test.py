"""Build, run and measure the Android 4.3 screen capture test.

    python capture_test.py -s SERIAL info
    python capture_test.py -s SERIAL h264 --size 1920x720 --bitrate 6000000 --seconds 15
    python capture_test.py -s SERIAL jpeg --size 960x360 --seconds 10

Results (video, one picture) go to build/ next to this file.
"""
import argparse
import os
import pathlib
import socket
import statistics
import struct
import subprocess
import threading
import time
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
BUILD = HERE / "build"
SDK = pathlib.Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"
JAR = "/data/local/tmp/capture-test.jar"
SOCKET = "coolplay-capture-test"


def build():
    source = HERE / "src/CaptureTest.java"
    jar = BUILD / "capture-test.jar"
    if jar.exists() and jar.stat().st_mtime > source.stat().st_mtime:
        return jar
    classes = BUILD / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    android = SDK / "platforms/android-18/android.jar"
    subprocess.run(["javac", "-nowarn", "-source", "8", "-target", "8", "-bootclasspath", str(android),
                    "-d", str(classes), str(source)], check=True)
    d8 = SDK / "build-tools/34.0.0/lib/d8.jar"
    subprocess.run(["java", "-cp", str(d8), "com.android.tools.r8.D8", "--min-api", "18", "--lib", str(android),
                    "--output", str(BUILD), *map(str, classes.glob("*.class"))], check=True)
    with zipfile.ZipFile(jar, "w") as z:
        z.write(BUILD / "classes.dex", "classes.dex")
    return jar


def recv(sock, n):
    data = bytearray()
    while len(data) < n:
        part = sock.recv(n - len(data))
        if not part:
            return None
        data += part
    return bytes(data)


def spread(name, values):
    if values:
        v = sorted(values)
        print(f"{name}: median {statistics.median(v):.0f} ms, 95% {v[int(len(v) * .95)]:.0f} ms, worst {v[-1]:.0f} ms")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-s", "--serial", required=True)
    ap.add_argument("mode", choices=["info", "h264", "jpeg"])
    ap.add_argument("--size", default="1920x720")
    ap.add_argument("--bitrate", type=int, default=6_000_000)
    ap.add_argument("--quality", type=int, default=60)
    ap.add_argument("--seconds", type=int, default=10)
    ap.add_argument("--tick", type=int, default=0, help="h264: force this many redraws per second")
    a = ap.parse_args()
    adb = ["adb", "-s", a.serial]

    def shell(cmd):
        return subprocess.run(adb + ["shell", cmd], capture_output=True, text=True).stdout.replace("\r", "")

    subprocess.run(adb + ["push", str(build()), JAR], check=True, capture_output=True)
    # The shell user cannot write the system's dalvik-cache, so use our own.
    run = (f"mkdir -p /data/local/tmp/dalvik-cache; ANDROID_DATA=/data/local/tmp CLASSPATH={JAR} "
           f"exec app_process /system/bin CaptureTest ")
    if a.mode == "info":
        print(shell(run + "info"))
        return

    w, h = a.size.split("x")
    rate = a.bitrate if a.mode == "h264" else a.quality
    helper = subprocess.Popen(adb + ["shell", run + f"{a.mode} {w} {h} {rate} {a.seconds} {a.tick}"],
                              stdout=subprocess.PIPE, text=True)
    log = []
    for line in helper.stdout:
        log.append(line.strip())
        if "listening" in line:
            break
    else:
        raise SystemExit("helper did not start:\n" + "\n".join(log))
    reader = threading.Thread(target=lambda: log.extend(x.strip() for x in helper.stdout), daemon=True)
    reader.start()

    port = int(subprocess.run(adb + ["forward", "tcp:0", f"localabstract:{SOCKET}"],
                              capture_output=True, text=True).stdout or 0)
    if not port:  # older adb does not pick a port itself
        port = 27283
        subprocess.run(adb + ["forward", f"tcp:{port}", f"localabstract:{SOCKET}"], check=True)
    try:
        sock = socket.create_connection(("127.0.0.1", port))
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        # Device clock minus PC clock, from the quickest of 20 round trips.
        best = None
        for _ in range(20):
            t0 = time.perf_counter_ns()
            sock.sendall(b"p")
            device = struct.unpack(">q", recv(sock, 8))[0]
            t1 = time.perf_counter_ns()
            if best is None or t1 - t0 < best[0]:
                best = (t1 - t0, device - (t0 + t1) // 2)
        print(f"adb round trip: {best[0] / 1e6:.1f} ms")

        cpu = {}
        def stat():
            v = list(map(int, shell("cat /proc/stat").split("\n")[0].split()[1:8]))
            return sum(v), v[3] + v[4]
        def sample():
            time.sleep(2)
            x = stat()
            time.sleep(max(1, a.seconds - 4))
            y = stat()
            cpu["during"] = 100 * (1 - (y[1] - x[1]) / max(1, y[0] - x[0]))
        x = stat(); time.sleep(3); y = stat()
        cpu["before"] = 100 * (1 - (y[1] - x[1]) / max(1, y[0] - x[0]))
        sampler = threading.Thread(target=sample)
        sampler.start()

        sock.sendall(b"s")
        frames, arrivals, device_ms, total_ms, size = [], [], [], [], 0
        while head := recv(sock, 24):
            captured, sent, flags, length = struct.unpack(">qqii", head)
            data = recv(sock, length)
            if data is None:
                break
            now = time.perf_counter_ns() + best[1]
            frames.append(data)
            size += length
            if flags & 2:  # codec setup data, not a picture
                continue
            arrivals.append(now)
            device_ms.append((sent - captured) / 1e6)
            total_ms.append((now - captured) / 1e6)
        sampler.join()
        helper.wait(10)
    finally:
        subprocess.run(adb + ["forward", "--remove", f"tcp:{port}"], capture_output=True)

    print("helper:", " | ".join(x for x in log if x))
    print(f"CPU in use: {cpu['before']:.0f}% before, {cpu.get('during', 0):.0f}% during")
    print(f"pictures: {len(arrivals)}, data: {size / 1e6:.1f} MB")
    if len(arrivals) > 1:
        span = (arrivals[-1] - arrivals[0]) / 1e9
        print(f"rate: {(len(arrivals) - 1) / span:.1f} per second, {size * 8 / 1e6 / span:.1f} Mbit/s")
        spread("gap between pictures", [(q - p) / 1e6 for p, q in zip(arrivals, arrivals[1:])])
        spread("captured to sent by the device", device_ms)
        spread("captured to received by the PC", total_ms)
    if not frames:
        return
    import cv2
    name = f"{a.serial}-{a.mode}-{a.size}"
    if a.mode == "jpeg":
        (BUILD / f"{name}.jpg").write_bytes(frames[-1])
        return
    video = BUILD / f"{name}.h264"
    video.write_bytes(b"".join(frames))
    cap, count, last = cv2.VideoCapture(str(video)), 0, None
    while True:
        ok, picture = cap.read()
        if not ok:
            break
        count, last = count + 1, picture
    print(f"decoded on the PC: {count} pictures")
    if last is not None:
        cv2.imwrite(str(BUILD / f"{name}.png"), last)


main()
