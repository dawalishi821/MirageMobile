package cn.mirage.mobilehelper;

import android.app.Dialog;
import android.os.Looper;

import androidx.activity.ComponentActivity;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.WeakHashMap;

/**
 * Lifecycle-scoped dialog tracker that ensures at most one active dialog per host
 * {@link ComponentActivity} without holding leaky global references or allowing cross-thread access.
 */
final class ActivityDialogSlot<D extends Dialog> {
    private final WeakHashMap<ComponentActivity, D> activeByHost = new WeakHashMap<>();

    @MainThread
    @Nullable
    D current(@Nullable ComponentActivity activity) {
        ensureMainThread();
        if (activity == null) {
            return null;
        }
        D dialog = activeByHost.get(activity);
        if (dialog != null && dialog.isShowing()) {
            return dialog;
        }
        activeByHost.remove(activity);
        return null;
    }

    @MainThread
    boolean isShowing(@Nullable ComponentActivity activity) {
        return current(activity) != null;
    }

    @MainThread
    void show(@NonNull ComponentActivity activity, @NonNull D dialog, @Nullable Runnable onDismiss) {
        ensureMainThread();
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        activeByHost.put(activity, dialog);
        DefaultLifecycleObserver observer = new DefaultLifecycleObserver() {
            @Override
            public void onDestroy(@NonNull LifecycleOwner owner) {
                if (activeByHost.get(activity) == dialog) {
                    activeByHost.remove(activity);
                }
                if (dialog.isShowing()) {
                    try {
                        dialog.dismiss();
                    } catch (IllegalArgumentException ignored) {
                        // Window already detached during host teardown.
                    }
                }
                activity.getLifecycle().removeObserver(this);
            }
        };
        activity.getLifecycle().addObserver(observer);
        dialog.setOnDismissListener(d -> {
            if (activeByHost.get(activity) == dialog) {
                activeByHost.remove(activity);
            }
            activity.getLifecycle().removeObserver(observer);
            if (onDismiss != null) {
                onDismiss.run();
            }
        });
        dialog.show();
    }

    private static void ensureMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("ActivityDialogSlot must be accessed on the main thread");
        }
    }
}
