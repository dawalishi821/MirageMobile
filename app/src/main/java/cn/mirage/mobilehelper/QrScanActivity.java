package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.mirage.mobilehelper.sync.SyncProtocol;

/**
 * Full-screen Camera2 + ZXing real-time QR scanner for {@code miragesync://pair?...} pairing URIs.
 */
public final class QrScanActivity extends AppCompatActivity {
    private static final String TAG = "MirageQrScan";
    static final String EXTRA_QR_URI = "scanned_qr_uri";
    private static final long DECODE_INTERVAL_MS = 110L;
    private static final int COLOR_BACK_SCRIM = 0x66000000;
    private static final int COLOR_OVERLAY_SCRIM = 0x88000000;
    private static final int COLOR_RETICLE_CORNER = 0xFF3482FF;

    private TextureView previewView;
    private Surface previewSurface;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;
    private int lastDisplayRotation = -1;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
            if (closed.get() || previewView == null) {
                return;
            }
            int rot = resolveDisplayRotation();
            if (rot != lastDisplayRotation && previewView.getWidth() > 0 && previewView.getHeight() > 0) {
                lastDisplayRotation = rot;
                applyPreviewTransform(previewView.getWidth(), previewView.getHeight());
            }
        }
    };

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private Size previewSize = new Size(1920, 1080);
    private Size yuvSize = new Size(1920, 1080);
    private int sensorOrientation = 90;
    private int aeCompensationStep = 0;

    private final QRCodeReader qrReader = new QRCodeReader();
    private final Map<DecodeHintType, Object> decodeHints = new EnumMap<>(DecodeHintType.class);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean matched = new AtomicBoolean(false);
    private long lastDecodeAttemptMs;
    private long lastInvalidToastMs;
    private int frameCounter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        decodeHints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        decodeHints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        decodeHints.put(DecodeHintType.CHARACTER_SET, "UTF-8");

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new TextureView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        View reticleOverlay = new ScanOverlayView(this);
        root.addView(reticleOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        ImageButton backBtn = new ImageButton(this);
        backBtn.setImageResource(R.drawable.ic_player_back);
        GradientDrawable backCircle = new GradientDrawable();
        backCircle.setShape(GradientDrawable.OVAL);
        backCircle.setColor(COLOR_BACK_SCRIM);
        backBtn.setBackground(backCircle);
        backBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        backBtn.setContentDescription(AppLocale.tr("返回", "Back"));
        backBtn.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams backLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.START);
        backLp.topMargin = dp(16);
        backLp.setMarginStart(dp(16));
        root.addView(backBtn, backLp);

        TextView hint = new TextView(this);
        hint.setText(AppLocale.tr("对准另一台 Mirage 设备的配对二维码", "Point camera at the pairing QR code"));
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(MirageType.SUBHEAD);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable hintPill = new GradientDrawable();
        hintPill.setCornerRadius(dp(12));
        hintPill.setColor(COLOR_OVERLAY_SCRIM);
        hint.setBackground(hintPill);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hintLp.bottomMargin = dp(32);
        root.addView(hint, hintLp);

        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            boolean rtl = view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            FrameLayout.LayoutParams bLp = (FrameLayout.LayoutParams) backBtn.getLayoutParams();
            bLp.topMargin = bars.top + dp(16);
            bLp.setMarginStart((rtl ? bars.right : bars.left) + dp(16));
            backBtn.setLayoutParams(bLp);
            FrameLayout.LayoutParams hLp = (FrameLayout.LayoutParams) hint.getLayoutParams();
            hLp.bottomMargin = bars.bottom + dp(32);
            hLp.leftMargin = bars.left + dp(16);
            hLp.rightMargin = bars.right + dp(16);
            hint.setLayoutParams(hLp);
            return insets;
        });

        setContentView(root);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (previewView != null) {
            previewView.post(() -> {
                if (!closed.get() && previewView.getWidth() > 0 && previewView.getHeight() > 0) {
                    lastDisplayRotation = resolveDisplayRotation();
                    applyPreviewTransform(previewView.getWidth(), previewView.getHeight());
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        closed.set(false);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        lastDisplayRotation = resolveDisplayRotation();
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        }
        startBackgroundThread();
        previewView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
                openCamera(width, height);
            }

            @Override
            public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
                applyPreviewTransform(width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {}
        });
        if (previewView.isAvailable()) {
            openCamera(previewView.getWidth(), previewView.getHeight());
        }
    }

    @Override
    protected void onPause() {
        closed.set(true);
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
        }
        closeCamera();
        stopBackgroundThread();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        closed.set(true);
        qrReader.reset();
        super.onDestroy();
    }

    private void startBackgroundThread() {
        if (backgroundThread != null) {
            return;
        }
        backgroundThread = new HandlerThread("mirage-qr-camera");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (backgroundThread != null) {
            backgroundThread.quitSafely();
            try {
                backgroundThread.join(1000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (!backgroundThread.isAlive()) {
                backgroundThread = null;
                backgroundHandler = null;
            } else {
                Log.w(TAG, "Camera background thread still alive after quit timeout");
            }
        }
    }

    private void openCamera(int viewWidth, int viewHeight) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, AppLocale.tr("请先授予相机权限", "Camera permission required"), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            finish();
            return;
        }
        try {
            String cameraId = chooseBackCamera(manager);
            if (cameraId == null) {
                Toast.makeText(this, AppLocale.tr("未找到可用摄像头", "No camera available"), Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraId);
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 90;

            Range<Integer> aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            aeCompensationStep = 0;
            if (aeRange != null && aeStep != null && aeStep.floatValue() > 0f) {
                int desired = Math.round(-0.67f / aeStep.floatValue());
                int clamped = Math.max(aeRange.getLower(), Math.min(aeRange.getUpper(), desired));
                if (aeRange.contains(clamped)) {
                    aeCompensationStep = clamped;
                }
            }

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                previewSize = chooseOptimalSize(map.getOutputSizes(SurfaceTexture.class), 1920, 1080);
                yuvSize = chooseOptimalSize(map.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1080);
                imageReader = ImageReader.newInstance(
                        yuvSize.getWidth(), yuvSize.getHeight(), ImageFormat.YUV_420_888, 2);
                imageReader.setOnImageAvailableListener(this::onImageAvailable, backgroundHandler);
            }
            Log.d(TAG, "Opening camera=" + cameraId + " preview=" + previewSize
                    + " yuv=" + yuvSize + " aeComp=" + aeCompensationStep);
            applyPreviewTransform(viewWidth, viewHeight);
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    if (closed.get()) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    startPreviewSession();
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    camera.close();
                    cameraDevice = null;
                    mainHandler.post(() -> {
                        if (closed.get() || isFinishing() || isDestroyed()) {
                            return;
                        }
                        Toast.makeText(QrScanActivity.this,
                                AppLocale.tr("相机启动失败", "Failed to open camera"), Toast.LENGTH_SHORT).show();
                        finish();
                    });
                }
            }, backgroundHandler);
        } catch (CameraAccessException | SecurityException error) {
            Toast.makeText(this, AppLocale.tr("无法打开相机", "Unable to access camera"), Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    // CameraDevice.createCaptureSession(List, ...) is kept for minSdk 29 compatibility.
    @SuppressWarnings("deprecation")
    private void startPreviewSession() {
        if (cameraDevice == null || !previewView.isAvailable() || imageReader == null) {
            return;
        }
        SurfaceTexture texture = previewView.getSurfaceTexture();
        if (texture == null) {
            return;
        }
        texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        Surface nextPreviewSurface = new Surface(texture);
        previewSurface = nextPreviewSurface;
        Surface readerSurface = imageReader.getSurface();
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(nextPreviewSurface);
            builder.addTarget(readerSurface);
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            if (aeCompensationStep != 0) {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeCompensationStep);
            }

            cameraDevice.createCaptureSession(
                    Arrays.asList(nextPreviewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            if (cameraDevice == null || closed.get()) {
                                return;
                            }
                            captureSession = session;
                            try {
                                session.setRepeatingRequest(builder.build(), null, backgroundHandler);
                            } catch (CameraAccessException ignored) {
                                // Ignored: camera hardware unavailable.
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {}
                    },
                    backgroundHandler);
        } catch (CameraAccessException ignored) {
            // Ignored: camera hardware unavailable.
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            try {
                captureSession.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            captureSession = null;
        }
        if (cameraDevice != null) {
            try {
                cameraDevice.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            cameraDevice = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            imageReader = null;
        }
        if (previewSurface != null) {
            try {
                previewSurface.release();
            } catch (Exception ignored) {
                // Ignored: best-effort cleanup.
            }
            previewSurface = null;
        }
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            if (closed.get() || matched.get()) {
                return;
            }
            image = reader.acquireLatestImage();
            if (image == null || matched.get() || closed.get()) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - lastDecodeAttemptMs < DECODE_INTERVAL_MS) {
                return;
            }
            lastDecodeAttemptMs = now;
            frameCounter++;

            byte[] yData = extractYPlane(image);
            int width = image.getWidth();
            int height = image.getHeight();

            String text = decodeMultiStrategy(yData, width, height, (frameCounter & 1) == 0);
            if (text != null && !text.isEmpty()) {
                try {
                    SyncProtocol.QrPairingPayload.parseUri(text);
                    Log.d(TAG, "Decoded valid Mirage pairing QR (" + text.length() + " chars)");
                    if (matched.compareAndSet(false, true)) {
                        mainHandler.post(() -> {
                            if (closed.get() || isFinishing() || isDestroyed()) {
                                return;
                            }
                            Intent result = new Intent();
                            result.putExtra(EXTRA_QR_URI, text);
                            setResult(RESULT_OK, result);
                            finish();
                        });
                    }
                } catch (IllegalArgumentException invalidUri) {
                    if (now - lastInvalidToastMs > 2000L) {
                        lastInvalidToastMs = now;
                        mainHandler.post(() -> {
                            if (closed.get() || isFinishing() || isDestroyed()) {
                                return;
                            }
                            Toast.makeText(
                                    QrScanActivity.this,
                                    AppLocale.tr("非 Mirage 配对二维码", "Not a Mirage pairing QR code"),
                                    Toast.LENGTH_SHORT).show();
                        });
                    }
                }
            }
        } catch (IllegalStateException closedReader) {
            // ImageReader was closed concurrently on the main thread during teardown.
            Log.d(TAG, "Ignoring image callback from closed ImageReader", closedReader);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private String decodeMultiStrategy(byte[] yData, int width, int height, boolean includeFullFrame) {
        int cropSide = Math.max(64, Math.round(Math.min(width, height) * 0.78f));
        int cropLeft = Math.max(0, (width - cropSide) / 2);
        int cropTop = Math.max(0, (height - cropSide) / 2);
        PlanarYUVLuminanceSource center = new PlanarYUVLuminanceSource(
                yData, width, height, cropLeft, cropTop, cropSide, cropSide, false);

        String hit = tryDecodeSource(center, true);
        if (hit != null) {
            return hit;
        }

        hit = tryDecodeSource(center, false);
        if (hit != null) {
            return hit;
        }

        if (includeFullFrame) {
            PlanarYUVLuminanceSource full = new PlanarYUVLuminanceSource(
                    yData, width, height, 0, 0, width, height, false);
            hit = tryDecodeSource(full, true);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private String tryDecodeSource(PlanarYUVLuminanceSource source, boolean hybrid) {
        try {
            BinaryBitmap bitmap = new BinaryBitmap(
                    hybrid ? new HybridBinarizer(source) : new GlobalHistogramBinarizer(source));
            Result decoded = qrReader.decode(bitmap, decodeHints);
            return decoded != null ? decoded.getText() : null;
        } catch (NotFoundException ignored) {
            return null;
        } catch (Exception ignored) {
            return null;
        } finally {
            qrReader.reset();
        }
    }

    private static byte[] extractYPlane(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        byte[] out = new byte[width * height];
        if (pixelStride == 1 && rowStride == width) {
            buf.get(out, 0, out.length);
            return out;
        }
        byte[] row = new byte[rowStride];
        for (int y = 0; y < height; y++) {
            int remaining = Math.min(rowStride, buf.remaining());
            if (remaining <= 0) {
                break;
            }
            buf.get(row, 0, remaining);
            int dstOffset = y * width;
            if (pixelStride == 1) {
                System.arraycopy(row, 0, out, dstOffset, Math.min(width, remaining));
            } else {
                for (int x = 0; x < width && x * pixelStride < remaining; x++) {
                    out[dstOffset + x] = row[x * pixelStride];
                }
            }
        }
        return out;
    }

    private void applyPreviewTransform(int viewWidth, int viewHeight) {
        if (previewView == null || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        int displayRotation = resolveDisplayRotation();
        lastDisplayRotation = displayRotation;
        PreviewTransformSpec spec = computePreviewTransform(
                viewWidth,
                viewHeight,
                previewSize.getWidth(),
                previewSize.getHeight(),
                sensorOrientation,
                displayRotation);
        float cx = viewWidth / 2f;
        float cy = viewHeight / 2f;
        Matrix matrix = new Matrix();
        matrix.setScale(spec.baseScaleX(), spec.baseScaleY(), cx, cy);
        if (spec.rotationDegrees() != 0) {
            matrix.postRotate(spec.rotationDegrees(), cx, cy);
        }
        matrix.postScale(spec.fillScale(), spec.fillScale(), cx, cy);
        mainHandler.post(() -> previewView.setTransform(matrix));
    }

    record PreviewTransformSpec(float baseScaleX, float baseScaleY, int rotationDegrees, float fillScale) {}

    /**
     * Computes center-crop {@link TextureView} transform parameters for any camera sensor
     * orientation and display rotation (portrait or landscape tablets).
     */
    static PreviewTransformSpec computePreviewTransform(
            int viewWidth,
            int viewHeight,
            int bufferWidth,
            int bufferHeight,
            int sensorOrientation,
            int displayRotation) {
        float safeViewW = Math.max(1f, viewWidth);
        float safeViewH = Math.max(1f, viewHeight);
        float safeBufW = Math.max(1f, bufferWidth);
        float safeBufH = Math.max(1f, bufferHeight);
        boolean sensorQuarterTurn = sensorOrientation == 90 || sensorOrientation == 270;
        float naturalW = sensorQuarterTurn ? safeBufH : safeBufW;
        float naturalH = sensorQuarterTurn ? safeBufW : safeBufH;

        int rotationDegrees = switch (displayRotation) {
            case Surface.ROTATION_90 -> -90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 90;
            default -> 0;
        };
        boolean rotatedQuarterTurn = rotationDegrees == -90 || rotationDegrees == 90;
        float orientedW = rotatedQuarterTurn ? naturalH : naturalW;
        float orientedH = rotatedQuarterTurn ? naturalW : naturalH;

        float baseScaleX = naturalW / safeViewW;
        float baseScaleY = naturalH / safeViewH;
        float fillScale = Math.max(safeViewW / orientedW, safeViewH / orientedH);
        return new PreviewTransformSpec(baseScaleX, baseScaleY, rotationDegrees, fillScale);
    }

    private int resolveDisplayRotation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Display attached = getDisplay();
            if (attached != null) {
                return attached.getRotation();
            }
        }
        return legacyDisplayRotation();
    }

    @SuppressWarnings("deprecation")
    private int legacyDisplayRotation() {
        WindowManager wm = getWindowManager();
        if (wm != null && wm.getDefaultDisplay() != null) {
            return wm.getDefaultDisplay().getRotation();
        }
        return Surface.ROTATION_0;
    }

    private static String chooseBackCamera(CameraManager manager) throws CameraAccessException {
        String[] ids = manager.getCameraIdList();
        for (String id : ids) {
            CameraCharacteristics chars = manager.getCameraCharacteristics(id);
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return ids.length > 0 ? ids[0] : null;
    }

    private static Size chooseOptimalSize(Size[] choices, int targetW, int targetH) {
        if (choices == null || choices.length == 0) {
            return new Size(targetW, targetH);
        }
        Size best = null;
        long bestDiff = Long.MAX_VALUE;
        for (Size s : choices) {
            if (s.getWidth() > 1920 || s.getHeight() > 1440) {
                continue;
            }
            long diff = Math.abs((long) s.getWidth() - targetW) + Math.abs((long) s.getHeight() - targetH);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best != null ? best : choices[0];
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class ScanOverlayView extends View {
        private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float maxReticlePx;

        ScanOverlayView(Context context) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            maxReticlePx = density * 300f;
            scrimPaint.setColor(COLOR_OVERLAY_SCRIM);
            cornerPaint.setColor(COLOR_RETICLE_CORNER);
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeCap(Paint.Cap.ROUND);
            cornerPaint.setStrokeWidth(density * 3.5f);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float side = Math.min(Math.min(w, h) * 0.64f, maxReticlePx);
            float left = (w - side) / 2f;
            float top = (h - side) / 2f;
            box.set(left, top, left + side, top + side);

            canvas.drawRect(0f, 0f, w, box.top, scrimPaint);
            canvas.drawRect(0f, box.bottom, w, h, scrimPaint);
            canvas.drawRect(0f, box.top, box.left, box.bottom, scrimPaint);
            canvas.drawRect(box.right, box.top, w, box.bottom, scrimPaint);

            float len = side * 0.12f;
            canvas.drawLine(box.left, box.top, box.left + len, box.top, cornerPaint);
            canvas.drawLine(box.left, box.top, box.left, box.top + len, cornerPaint);

            canvas.drawLine(box.right - len, box.top, box.right, box.top, cornerPaint);
            canvas.drawLine(box.right, box.top, box.right, box.top + len, cornerPaint);

            canvas.drawLine(box.left, box.bottom - len, box.left, box.bottom, cornerPaint);
            canvas.drawLine(box.left, box.bottom, box.left + len, box.bottom, cornerPaint);

            canvas.drawLine(box.right - len, box.bottom, box.right, box.bottom, cornerPaint);
            canvas.drawLine(box.right, box.bottom - len, box.right, box.bottom, cornerPaint);
        }
    }
}
