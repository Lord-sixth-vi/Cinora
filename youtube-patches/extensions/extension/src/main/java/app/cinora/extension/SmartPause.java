package app.cinora.extension;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioManager;
import android.media.FaceDetector;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Size;
import android.view.KeyEvent;
import android.view.Surface;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Collections;

/**
 * Cinora Smart pause for YouTube.
 *
 * While a video is playing and the app is in front, the front camera looks for a face about once a second.
 * Frames are checked in memory and thrown away: nothing is recorded, saved or sent anywhere.
 * The video is paused with the system media key, so no code of the app has to be hooked.
 *
 * Rules learned from Cinora's own Smart pause:
 * never pause before a face has been seen, wait after play is pressed, and step back after wrong pauses.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class SmartPause {

    private static final int PERMISSION_REQUEST_CODE = 4217;
    private static final int MAX_PERMISSION_ASKS = 2;

    /** Time without a face before the video is paused. */
    private static final long NO_FACE_PAUSE_MS = 4000;
    /** Time after a video starts playing when it is never paused. */
    private static final long GRACE_AFTER_PLAY_MS = 3000;
    /** Time between two checks of a frame. */
    private static final long FRAME_INTERVAL_MS = 700;
    /** Time between two checks of the playing state. */
    private static final long POLL_MS = 1000;
    /** Pauses the user undoes this fast count as wrong. */
    private static final long WRONG_PAUSE_WINDOW_MS = 6000;
    private static final int WRONG_PAUSES_BEFORE_STEP_BACK = 3;
    private static final long WRONG_PAUSES_PERIOD_MS = 30_000;

    private static final String PREFS = "cinora_smart_pause";
    private static final String KEY_ASKS = "permission_asks";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Application app;
    private static AudioManager audio;
    private static SharedPreferences prefs;

    private static WeakReference<Activity> resumedActivity = new WeakReference<>(null);
    private static int resumedCount = 0;

    private static boolean pollScheduled = false;

    // Playback state, used only on the main thread.
    private static boolean wasPlaying = false;
    private static long playStartedAt = 0;
    private static boolean pausedByUs = false;
    private static long pausedAt = 0;
    private static long wrongPausesSince = 0;
    private static int wrongPauses = 0;
    private static boolean steppedBack = false;
    private static boolean noteShown = false;

    // Face state, written by the camera thread and read on the main thread.
    private static volatile boolean everSawFace = false;
    private static volatile long lastFaceAt = 0;
    private static volatile long lastFrameAt = 0;

    // Camera.
    private static HandlerThread cameraThread;
    private static Handler cameraHandler;
    private static CameraDevice camera;
    private static CameraCaptureSession session;
    private static ImageReader reader;
    private static boolean cameraOpening = false;
    private static int sensorOrientation = 0;
    private static long lastCheckedFrameAt = 0;

    private SmartPause() {
    }

    /** Called when the Application starts. */
    public static void init(Application application) {
        if (app != null) {
            return;
        }
        app = application;
        audio = (AudioManager) application.getSystemService(Context.AUDIO_SERVICE);
        prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(Activity activity) {
                resumedActivity = new WeakReference<>(activity);
                resumedCount++;
                schedulePoll();
            }

            @Override
            public void onActivityPaused(Activity activity) {
                resumedCount = Math.max(0, resumedCount - 1);
                if (resumedCount == 0) {
                    stopCamera();
                }
            }

            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
            }
        });
    }

    private static void schedulePoll() {
        if (pollScheduled) {
            return;
        }
        pollScheduled = true;
        MAIN.postDelayed(SmartPause::poll, POLL_MS);
    }

    private static boolean hasCameraPermission() {
        return app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private static void poll() {
        pollScheduled = false;
        try {
            pollInternal();
        } catch (Throwable t) {
            // Never let this feature crash the app.
            stopCamera();
        }
        if (resumedCount > 0) {
            schedulePoll();
        }
    }

    private static void pollInternal() {
        if (resumedCount == 0 || audio == null) {
            return;
        }

        final long now = System.currentTimeMillis();
        final boolean playing = audio.isMusicActive();

        if (playing && !wasPlaying) {
            // A video started or resumed.
            playStartedAt = now;
            if (pausedByUs && now - pausedAt < WRONG_PAUSE_WINDOW_MS && !everSawFaceRecently(now)) {
                // The user pressed play right after the pause, so the pause was wrong.
                registerWrongPause(now);
            }
            pausedByUs = false;
        }
        wasPlaying = playing;

        if (!playing) {
            if (pausedByUs) {
                // Look back at the screen to continue.
                keepCameraRunning();
                if (everSawFaceRecently(now) && hasFaceNow(now)) {
                    pausedByUs = false;
                    sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                }
            } else {
                stopCamera();
            }
            return;
        }

        if (steppedBack) {
            stopCamera();
            return;
        }

        if (!hasCameraPermission()) {
            maybeAskForPermission();
            return;
        }

        keepCameraRunning();

        if (now - playStartedAt < GRACE_AFTER_PLAY_MS) {
            return;
        }

        if (!everSawFace) {
            // Never pause before a face has been seen.
            if (!noteShown && now - playStartedAt > 15_000 && lastFrameAt != 0) {
                noteShown = true;
                Toast.makeText(app, "Smart pause cannot see your face yet, so it will not pause",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }

        if (lastFrameAt == 0 || now - lastFrameAt > 5000) {
            // The camera gives no frames, so nothing is known about the face.
            return;
        }

        if (now - lastFaceAt > NO_FACE_PAUSE_MS) {
            pausedByUs = true;
            pausedAt = now;
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        }
    }

    private static boolean hasFaceNow(long now) {
        return now - lastFaceAt < 1500 && lastFrameAt != 0;
    }

    private static boolean everSawFaceRecently(long now) {
        return everSawFace && now - lastFaceAt < 10_000;
    }

    private static void registerWrongPause(long now) {
        if (now - wrongPausesSince > WRONG_PAUSES_PERIOD_MS) {
            wrongPausesSince = now;
            wrongPauses = 0;
        }
        wrongPauses++;
        if (wrongPauses >= WRONG_PAUSES_BEFORE_STEP_BACK) {
            steppedBack = true;
            Toast.makeText(app, "Smart pause stepped back because it paused by mistake",
                    Toast.LENGTH_LONG).show();
        }
    }

    private static void sendMediaKey(int keyCode) {
        long time = android.os.SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_DOWN, keyCode, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_UP, keyCode, 0));
    }

    private static void maybeAskForPermission() {
        Activity activity = resumedActivity.get();
        if (activity == null || activity.isFinishing()) {
            return;
        }
        int asks = prefs.getInt(KEY_ASKS, 0);
        if (asks >= MAX_PERMISSION_ASKS) {
            return;
        }
        prefs.edit().putInt(KEY_ASKS, asks + 1).apply();
        activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, PERMISSION_REQUEST_CODE);
    }

    // region Camera

    private static void keepCameraRunning() {
        if (camera != null || cameraOpening || !hasCameraPermission()) {
            return;
        }
        startCamera();
    }

    private static void startCamera() {
        cameraOpening = true;
        try {
            CameraManager manager = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
            String frontId = null;
            CameraCharacteristics frontCharacteristics = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id;
                    frontCharacteristics = c;
                    break;
                }
            }
            if (frontId == null) {
                cameraOpening = false;
                steppedBack = true;
                return;
            }

            Integer orientation = frontCharacteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 0 : orientation;

            Size size = pickSize(frontCharacteristics);

            cameraThread = new HandlerThread("CinoraSmartPause");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(SmartPause::onFrame, cameraHandler);

            manager.openCamera(frontId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    camera = device;
                    cameraOpening = false;
                    try {
                        device.createCaptureSession(Collections.singletonList(reader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        try {
                                            CaptureRequest.Builder builder =
                                                    device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                            builder.addTarget(reader.getSurface());
                                            s.setRepeatingRequest(builder.build(), null, cameraHandler);
                                        } catch (Throwable t) {
                                            stopCamera();
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession s) {
                                        stopCamera();
                                    }
                                }, cameraHandler);
                    } catch (Throwable t) {
                        stopCamera();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    stopCamera();
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    stopCamera();
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            cameraOpening = false;
            stopCamera();
        }
    }

    /** The smallest size that is at least 320 pixels wide, as the face check does not need more. */
    private static Size pickSize(CameraCharacteristics characteristics) {
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size best = new Size(640, 480);
        if (map == null) {
            return best;
        }
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null) {
            return best;
        }
        long bestArea = Long.MAX_VALUE;
        for (Size s : sizes) {
            if (s.getWidth() >= 320 && s.getHeight() >= 240) {
                long area = (long) s.getWidth() * s.getHeight();
                if (area < bestArea) {
                    bestArea = area;
                    best = s;
                }
            }
        }
        return best;
    }

    private static void stopCamera() {
        cameraOpening = false;
        try {
            if (session != null) {
                session.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (camera != null) {
                camera.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (reader != null) {
                reader.close();
            }
        } catch (Throwable ignored) {
        }
        session = null;
        camera = null;
        reader = null;
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
            cameraHandler = null;
        }
        lastFrameAt = 0;
    }

    /** Runs on the camera thread. */
    private static void onFrame(ImageReader r) {
        Image image = null;
        try {
            image = r.acquireLatestImage();
            if (image == null) {
                return;
            }
            long now = System.currentTimeMillis();
            lastFrameAt = now;
            if (now - lastCheckedFrameAt < FRAME_INTERVAL_MS) {
                return;
            }
            lastCheckedFrameAt = now;

            if (detectFace(image)) {
                everSawFace = true;
                lastFaceAt = now;
            }
        } catch (Throwable ignored) {
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    /** Looks for a face in the brightness plane of the frame, turned the right way up. */
    private static boolean detectFace(Image image) {
        final int width = image.getWidth() & ~1;
        final int height = image.getHeight() & ~1;
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        final int rowStride = plane.getRowStride();
        final int pixelStride = plane.getPixelStride();

        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int v = buffer.get(y * rowStride + x * pixelStride) & 0xFF;
                pixels[y * width + x] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);

        int degrees = rotationNeeded();
        if (degrees != 0) {
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.postRotate(degrees);
            Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true);
            bitmap.recycle();
            bitmap = rotated;
        }

        // FaceDetector needs RGB 565 and an even width.
        int w = bitmap.getWidth() & ~1;
        int h = bitmap.getHeight();
        Bitmap input = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        new android.graphics.Canvas(input).drawBitmap(bitmap, 0, 0, null);
        bitmap.recycle();

        try {
            FaceDetector detector = new FaceDetector(w, h, 1);
            FaceDetector.Face[] faces = new FaceDetector.Face[1];
            int found = detector.findFaces(input, faces);
            return found > 0 && faces[0] != null && faces[0].confidence() >= 0.3f;
        } finally {
            input.recycle();
        }
    }

    /** The turn that puts the frame of the front camera upright, following the screen rotation. */
    private static int rotationNeeded() {
        int display = 0;
        Activity activity = resumedActivity.get();
        if (activity != null) {
            switch (activity.getWindowManager().getDefaultDisplay().getRotation()) {
                case Surface.ROTATION_90:
                    display = 90;
                    break;
                case Surface.ROTATION_180:
                    display = 180;
                    break;
                case Surface.ROTATION_270:
                    display = 270;
                    break;
                default:
                    display = 0;
            }
        }
        return (sensorOrientation + display) % 360;
    }

    // endregion
}
