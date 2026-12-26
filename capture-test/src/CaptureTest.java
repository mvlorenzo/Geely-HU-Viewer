import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.IBinder;
import android.os.Looper;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Screen capture test for Android 4.3, run with app_process as the adb shell user.
 *
 *   CaptureTest info
 *   CaptureTest h264 width height bitrate seconds [ticksPerSecond]
 *   CaptureTest jpeg width height quality seconds
 *
 * Packets on the socket: long captureNs, long sentNs, int flags, int length, bytes.
 * Both times are on the device's monotonic clock. captureNs is 0 when unknown.
 */
public class CaptureTest {
    static final String SOCKET = "coolplay-capture-test";
    static final int SCREEN_W = 1920, SCREEN_H = 720;

    static class Packet {
        long captureNs;
        int flags;
        byte[] data;
    }

    static final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<Packet>(60);
    static volatile boolean stop;
    static int dropped;

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        if (args.length == 0 || args[0].equals("info")) {
            info();
            return;
        }
        int w = Integer.parseInt(args[1]), h = Integer.parseInt(args[2]);
        int rate = Integer.parseInt(args[3]);
        final int seconds = Math.min(120, Integer.parseInt(args[4]));

        // Whatever goes wrong, do not stay behind on the head unit.
        Thread watchdog = new Thread() {
            public void run() {
                try { Thread.sleep((seconds + 25) * 1000L); } catch (InterruptedException e) { }
                System.out.println("watchdog: exiting");
                System.exit(3);
            }
        };
        watchdog.setDaemon(true);
        watchdog.start();

        LocalServerSocket server = new LocalServerSocket(SOCKET);
        System.out.println("listening");
        LocalSocket client = server.accept();
        InputStream in = client.getInputStream();
        final DataOutputStream out = new DataOutputStream(client.getOutputStream());
        // Clock check: answer each 'p' with our time, begin on 's'.
        for (int c = in.read(); c != 's'; c = in.read()) {
            if (c < 0) return;
            out.writeLong(System.nanoTime());
            out.flush();
        }

        Thread writer = new Thread() {
            public void run() {
                try {
                    while (!stop || !queue.isEmpty()) {
                        Packet p = queue.poll(100, TimeUnit.MILLISECONDS);
                        if (p == null) continue;
                        ByteBuffer head = ByteBuffer.allocate(24);
                        head.putLong(p.captureNs).putLong(System.nanoTime());
                        head.putInt(p.flags).putInt(p.data.length);
                        out.write(head.array());
                        out.write(p.data);
                        out.flush();
                    }
                } catch (Exception e) {
                    System.out.println("writer: " + e);
                    stop = true;
                }
            }
        };
        writer.start();

        int code = 0;
        try {
            if (args[0].equals("h264")) h264(w, h, rate, seconds, args.length > 5 ? Integer.parseInt(args[5]) : 0);
            else jpeg(w, h, rate, seconds);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            code = 1;
        }
        stop = true;
        writer.join(3000);
        client.close();
        server.close();
        System.out.println("done, dropped packets: " + dropped);
        System.exit(code);
    }

    static void info() {
        for (int i = 0; i < MediaCodecList.getCodecCount(); i++) {
            MediaCodecInfo c = MediaCodecList.getCodecInfoAt(i);
            if (!c.isEncoder()) continue;
            for (String type : c.getSupportedTypes()) {
                if (!type.equals("video/avc")) continue;
                StringBuilder s = new StringBuilder(c.getName()).append(" colors:");
                MediaCodecInfo.CodecCapabilities caps = c.getCapabilitiesForType(type);
                for (int f : caps.colorFormats) s.append(" 0x").append(Integer.toHexString(f));
                s.append(" profile/level:");
                for (MediaCodecInfo.CodecProfileLevel p : caps.profileLevels)
                    s.append(" ").append(p.profile).append("/").append(p.level);
                System.out.println(s);
            }
        }
    }

    static void send(Packet p) {
        if (!queue.offer(p)) dropped++;
    }

    static Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = Class.forName("android.view.SurfaceControl").getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    static void h264(int w, int h, int bitrate, int seconds, int tick) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        IBinder display = null;
        Surface surface = null;
        try {
            System.out.println("encoder: " + codec.getName());
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();

            display = (IBinder) call("createDisplay",
                    new Class<?>[]{String.class, boolean.class}, "coolplay-capture-test", false);
            call("openTransaction", new Class<?>[0]);
            try {
                call("setDisplaySurface", new Class<?>[]{IBinder.class, Surface.class}, display, surface);
                call("setDisplayProjection", new Class<?>[]{IBinder.class, int.class, Rect.class, Rect.class},
                        display, 0, new Rect(0, 0, SCREEN_W, SCREEN_H), new Rect(0, 0, w, h));
                call("setDisplayLayerStack", new Class<?>[]{IBinder.class, int.class}, display, 0);
            } finally {
                call("closeTransaction", new Class<?>[0]);
            }

            if (tick > 0) startTicking(tick);
            ByteBuffer[] buffers = codec.getOutputBuffers();
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            long end = System.nanoTime() + seconds * 1000000000L;
            while (!stop && System.nanoTime() < end) {
                int i = codec.dequeueOutputBuffer(b, 100000);
                if (i == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) buffers = codec.getOutputBuffers();
                if (i < 0) continue;
                Packet p = new Packet();
                p.captureNs = b.presentationTimeUs * 1000;
                p.flags = b.flags;
                p.data = new byte[b.size];
                buffers[i].position(b.offset);
                buffers[i].get(p.data);
                buffers[i].clear();
                codec.releaseOutputBuffer(i, false);
                send(p);
            }
        } finally {
            // Take the display away before the encoder it draws into.
            // 4.3 has no destroyDisplay: the display goes when this process ends.
            if (display != null) {
                call("openTransaction", new Class<?>[0]);
                call("setDisplaySurface", new Class<?>[]{IBinder.class, Surface.class}, display, null);
                call("closeTransaction", new Class<?>[0]);
            }
            try { codec.stop(); } catch (Exception e) { System.out.println("stop: " + e); }
            codec.release();
            if (surface != null) surface.release();
        }
    }

    /**
     * The encoder keeps each picture until the next one comes, and a still screen makes none.
     * Redrawing a nearly transparent 2x2 dot in the corner makes the screen compose again.
     */
    static void startTicking(final int perSecond) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Class<?> session = Class.forName("android.view.SurfaceSession");
        final Object dot = sc.getConstructor(session, String.class, int.class, int.class, int.class, int.class)
                .newInstance(session.getConstructor().newInstance(), "coolplay-capture-tick", 2, 2,
                        android.graphics.PixelFormat.RGBA_8888, 4 /* hidden */);
        final Surface surface = Surface.class.getConstructor().newInstance();
        Surface.class.getMethod("copyFrom", sc).invoke(surface, dot);
        call("openTransaction", new Class<?>[0]);
        try {
            sc.getMethod("setLayerStack", int.class).invoke(dot, 0);
            sc.getMethod("setLayer", int.class).invoke(dot, 0x3fffffff);
            sc.getMethod("setPosition", float.class, float.class).invoke(dot, 0f, 0f);
            sc.getMethod("show").invoke(dot);
        } finally {
            call("closeTransaction", new Class<?>[0]);
        }
        Thread t = new Thread() {
            public void run() {
                try {
                    for (int n = 0; !stop; n++) {
                        android.graphics.Canvas c = surface.lockCanvas(null);
                        c.drawColor((1 + n % 2) << 24, android.graphics.PorterDuff.Mode.SRC);
                        surface.unlockCanvasAndPost(c);
                        Thread.sleep(1000 / perSecond);
                    }
                } catch (Exception e) {
                    System.out.println("tick: " + e);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    static void jpeg(int w, int h, int quality, int seconds) throws Exception {
        long end = System.nanoTime() + seconds * 1000000000L;
        while (!stop && System.nanoTime() < end) {
            // Falling behind would only add delay: wait for the last picture to leave.
            if (queue.size() > 1) { Thread.sleep(5); continue; }
            Packet p = new Packet();
            p.captureNs = System.nanoTime();
            Bitmap shot = (Bitmap) call("screenshot", new Class<?>[]{int.class, int.class}, w, h);
            if (shot == null) throw new IllegalStateException("screenshot returned nothing");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(200000);
            shot.compress(Bitmap.CompressFormat.JPEG, quality, bytes);
            shot.recycle();
            p.data = bytes.toByteArray();
            send(p);
        }
    }
}
