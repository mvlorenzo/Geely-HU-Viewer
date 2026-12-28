import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Shows an Android 4.3 head unit on the PC: sends its screen, receives touches and keys.
 * Run by window.py with app_process as the adb shell user: HeadUnitMirror width height bitrate
 * videoWidth videoHeight
 *
 * To the PC:   long captureNs, int flags, int length, bytes. Flag 2 is H.264 setup, 0x200 a JPEG.
 * From the PC: 'p' (answered with our clock, only before 's'), 's' start, then
 *              'b' still there, 't' byte action, float x, float y, 'k' int keyCode.
 */
public class HeadUnitMirror {
    static final int JPEG = 0x200;
    static final int REDRAWS_PER_SECOND = 30;
    static final long SILENCE_MS = 5000;

    static class Packet {
        long captureNs;
        int flags;
        byte[] data;
    }

    static final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<Packet>(30);
    static volatile boolean stop;
    static volatile long lastHeard;
    static boolean waitForKeyFrame;
    static int screenW, screenH, videoW, videoH;

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        screenW = Integer.parseInt(args[0]);
        screenH = Integer.parseInt(args[1]);
        int bitrate = Integer.parseInt(args[2]);
        videoW = Integer.parseInt(args[3]);
        videoH = Integer.parseInt(args[4]);

        lastHeard = SystemClock.uptimeMillis();
        // Never stay behind on the head unit once the PC is gone, whatever else is stuck.
        Thread watchdog = new Thread() {
            public void run() {
                while (SystemClock.uptimeMillis() - lastHeard < SILENCE_MS * 2) SystemClock.sleep(500);
                System.out.println("no word from the PC, leaving");
                System.exit(3);
            }
        };
        watchdog.setDaemon(true);
        watchdog.start();

        LocalServerSocket server = new LocalServerSocket("coolplay-head-unit-window");
        System.out.println("listening");
        LocalSocket client = server.accept();
        server.close();
        int uid = client.getPeerCredentials().getUid();
        if (uid != 0 && uid != 2000) throw new SecurityException("not adb: uid " + uid);

        final DataInputStream in = new DataInputStream(client.getInputStream());
        final DataOutputStream out = new DataOutputStream(client.getOutputStream());
        for (int c = in.read(); c != 's'; c = in.read()) {
            if (c < 0) return;
            out.writeLong(System.nanoTime());
            out.flush();
        }

        Thread writer = new Thread() {
            public void run() {
                try {
                    while (!stop) {
                        Packet p = queue.poll(100, TimeUnit.MILLISECONDS);
                        if (p == null) continue;
                        byte[] head = ByteBuffer.allocate(16).putLong(p.captureNs)
                                .putInt(p.flags).putInt(p.data.length).array();
                        out.write(head);
                        out.write(p.data);
                        out.flush();
                    }
                } catch (Exception e) {
                    stop = true;
                }
            }
        };
        writer.start();

        Thread reader = new Thread() {
            public void run() {
                try {
                    readInput(in);
                } catch (IOException e) {
                    // The PC closed the connection.
                } catch (Exception e) {
                    e.printStackTrace(System.out);
                }
                stop = true;
            }
        };
        reader.start();

        int code = 0;
        try {
            video(bitrate);
        } catch (Throwable t) {
            System.out.println("no H.264 (" + t + "), sending screenshots");
            try {
                screenshots();
            } catch (Throwable t2) {
                t2.printStackTrace(System.out);
                code = 1;
            }
        }
        stop = true;
        releaseTouch();
        System.exit(code);
    }

    // ---- Touch and keys ----

    static Object inputManager;
    static Method inject;
    static boolean touching;
    static long downTime;
    static float lastX, lastY;

    static void readInput(DataInputStream in) throws Exception {
        Class<?> im = Class.forName("android.hardware.input.InputManager");
        inputManager = im.getMethod("getInstance").invoke(null);
        inject = im.getMethod("injectInputEvent", InputEvent.class, int.class);
        while (!stop) {
            int type = in.readByte();
            lastHeard = SystemClock.uptimeMillis();
            if (type == 't') {
                int action = in.readByte();
                touch(action, in.readFloat(), in.readFloat());
            } else if (type == 'k') {
                int key = in.readInt();
                if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_HOME) key(key);
            } else if (type != 'b') {
                throw new IOException("unknown message " + type);
            }
        }
    }

    static synchronized void touch(int action, float x, float y) throws Exception {
        boolean down = action == MotionEvent.ACTION_DOWN;
        if (down == touching) {
            if (!down) return;
            touch(MotionEvent.ACTION_CANCEL, lastX, lastY);
        } else if (!down && !touching) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (down) downTime = now;
        touching = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE;
        lastX = Math.max(0, Math.min(screenW - 1, x));
        lastY = Math.max(0, Math.min(screenH - 1, y));
        MotionEvent e = MotionEvent.obtain(downTime, now, action, lastX, lastY,
                touching ? 1f : 0f, 1f, 0, 1f, 1f, 0, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        inject.invoke(inputManager, e, 0);
        e.recycle();
    }

    static void releaseTouch() {
        try {
            if (touching) touch(MotionEvent.ACTION_CANCEL, lastX, lastY);
        } catch (Exception e) {
            System.out.println("release: " + e);
        }
    }

    static void key(int code) throws Exception {
        long now = SystemClock.uptimeMillis();
        for (int action = KeyEvent.ACTION_DOWN; action <= KeyEvent.ACTION_UP; action++)
            inject.invoke(inputManager, new KeyEvent(now, now, action, code, 0, 0, -1, 0,
                    KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD), 0);
    }

    // ---- Screen ----

    static Object control(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = Class.forName("android.view.SurfaceControl").getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    static void video(int bitrate) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", videoW, videoH);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, REDRAWS_PER_SECOND);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        IBinder display = null;
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface surface = codec.createInputSurface();
            codec.start();

            display = (IBinder) control("createDisplay",
                    new Class<?>[]{String.class, boolean.class}, "coolplay-head-unit-window", false);
            Rect screen = new Rect(0, 0, screenW, screenH);
            control("openTransaction", new Class<?>[0]);
            try {
                control("setDisplaySurface", new Class<?>[]{IBinder.class, Surface.class}, display, surface);
                control("setDisplayProjection", new Class<?>[]{IBinder.class, int.class, Rect.class, Rect.class},
                        display, 0, screen, new Rect(0, 0, videoW, videoH));
                control("setDisplayLayerStack", new Class<?>[]{IBinder.class, int.class}, display, 0);
            } finally {
                control("closeTransaction", new Class<?>[0]);
            }
            keepRedrawing();

            ByteBuffer[] buffers = codec.getOutputBuffers();
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            while (!stop) {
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
                sendVideo(p);
            }
        } finally {
            // Take the display away before the encoder it draws into. 4.3 has no destroyDisplay:
            // the display itself goes when this process ends.
            if (display != null) {
                control("openTransaction", new Class<?>[0]);
                control("setDisplaySurface", new Class<?>[]{IBinder.class, Surface.class}, display, null);
                control("closeTransaction", new Class<?>[0]);
            }
            codec.release();
        }
    }

    /** On a slow connection, skip to the next key frame: later pictures need every one before them. */
    static void sendVideo(Packet p) {
        boolean setup = (p.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        if (waitForKeyFrame && !setup) {
            if ((p.flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) == 0) return;
            waitForKeyFrame = false;
        }
        if (!queue.offer(p)) waitForKeyFrame = true;
    }

    /**
     * The car's encoder keeps each picture until the next one comes, and a still screen makes none.
     * Redrawing a nearly transparent 2x2 dot in the corner makes the screen compose again.
     */
    static void keepRedrawing() throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        Class<?> session = Class.forName("android.view.SurfaceSession");
        final Object dot = sc.getConstructor(session, String.class, int.class, int.class, int.class, int.class)
                .newInstance(session.getConstructor().newInstance(), "coolplay-window-redraw", 2, 2,
                        PixelFormat.RGBA_8888, 4 /* hidden */);
        final Surface surface = Surface.class.getConstructor().newInstance();
        Surface.class.getMethod("copyFrom", sc).invoke(surface, dot);
        control("openTransaction", new Class<?>[0]);
        try {
            sc.getMethod("setLayerStack", int.class).invoke(dot, 0);
            sc.getMethod("setLayer", int.class).invoke(dot, 0x3fffffff);
            sc.getMethod("setPosition", float.class, float.class).invoke(dot, 0f, 0f);
            sc.getMethod("show").invoke(dot);
        } finally {
            control("closeTransaction", new Class<?>[0]);
        }
        Thread t = new Thread() {
            public void run() {
                try {
                    for (int n = 0; !stop; n++) {
                        Canvas c = surface.lockCanvas(null);
                        c.drawColor((1 + n % 2) << 24, PorterDuff.Mode.SRC);
                        surface.unlockCanvasAndPost(c);
                        Thread.sleep(1000 / REDRAWS_PER_SECOND);
                    }
                } catch (Exception e) {
                    System.out.println("redraw: " + e);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    /** For units whose encoder cannot take the screen, such as the 4.3 emulator. */
    static void screenshots() throws Exception {
        while (!stop) {
            if (queue.size() > 1) { Thread.sleep(5); continue; }
            Packet p = new Packet();
            p.captureNs = System.nanoTime();
            p.flags = JPEG;
            Bitmap shot = (Bitmap) control("screenshot", new Class<?>[]{int.class, int.class},
                    screenW / 2, screenH / 2);
            if (shot == null) throw new IllegalStateException("screenshot returned nothing");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(200000);
            shot.compress(Bitmap.CompressFormat.JPEG, 60, bytes);
            shot.recycle();
            p.data = bytes.toByteArray();
            queue.offer(p);
        }
    }
}
