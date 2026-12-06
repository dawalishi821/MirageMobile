package cn.mirage.mobilehelper;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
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
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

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

    private TextureView previewView;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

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
        root.setBackgroundColor(0xFF000000);

        previewView = new TextureView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        View reticleOverlay = new ScanOverlayView(this);
        root.addView(reticleOverlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        ImageButton backBtn = new ImageButton(this);
        backBtn.setImageResource(R.drawable.ic_player_back);
        GradientDrawable backCircle = new GradientDrawable();
        backCircle.setShape(GradientDrawable.OVAL);
        backCircle.setColor(0x66000000);
        backBtn.setBackground(backCircle);
        backBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        backBtn.setContentDescription(AppLocale.tr("返回", "Back"));
        backBtn.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams backLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.START);
        backLp.topMargin = dp(48);
        backLp.setMarginStart(dp(16));
        root.addView(backBtn, backLp);

        TextView hint = new TextView(this);
        hint.setText(AppLocale.tr("对准另一台 Mirage 设备的配对二维码", "Point camera at the pairing QR code"));
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(MirageType.SUBHEAD);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable hintPill = new GradientDrawable();
        hintPill.setCornerRadius(dp(12));
        hintPill.setColor(0x88000000);
        hint.setBackground(hintPill);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hintLp.bottomMargin = dp(72);
        root.addView(hint, hintLp);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        closed.set(false);
        startBackgroundThread();
        if (previewView.isAvailable()) {
            openCamera(previewView.getWidth(), previewView.getHeight());
        } else {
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
        }
    }

    @Override
    protected void onPause() {
        closed.set(true);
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
            backgroundThread = null;
            backgroundHandler = null;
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
        Surface previewSurface = new Surface(texture);
        Surface readerSurface = imageReader.getSurface();
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            builder.addTarget(readerSurface);
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            if (aeCompensationStep != 0) {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeCompensationStep);
            }

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, readerSurface),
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
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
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
                            Intent result = new Intent();
                            result.putExtra(EXTRA_QR_URI, text);
                            setResult(RESULT_OK, result);
                            finish();
                        });
                    }
                } catch (IllegalArgumentException invalidUri) {
                    if (now - lastInvalidToastMs > 2000L) {
                        lastInvalidToastMs = now;
                        mainHandler.post(() -> Toast.makeText(
                                QrScanActivity.this,
                                AppLocale.tr("非 Mirage 配对二维码", "Not a Mirage pairing QR code"),
                                Toast.LENGTH_SHORT).show());
                    }
                }
            }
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
        float previewW = (sensorOrientation == 90 || sensorOrientation == 270)
                ? previewSize.getHeight() : previewSize.getWidth();
        float previewH = (sensorOrientation == 90 || sensorOrientation == 270)
                ? previewSize.getWidth() : previewSize.getHeight();
        float scaleX = viewWidth / previewW;
        float scaleY = viewHeight / previewH;
        float scale = Math.max(scaleX, scaleY);
        Matrix matrix = new Matrix();
        matrix.setScale((previewW * scale) / viewWidth, (previewH * scale) / viewHeight,
                viewWidth / 2f, viewHeight / 2f);
        mainHandler.post(() -> previewView.setTransform(matrix));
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

        ScanOverlayView(Context context) {
            super(context);
            scrimPaint.setColor(0x88000000);
            cornerPaint.setColor(0xFF3482FF);
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeCap(Paint.Cap.ROUND);
            cornerPaint.setStrokeWidth(context.getResources().getDisplayMetrics().density * 3.5f);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float side = Math.min(w, h) * 0.64f;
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
