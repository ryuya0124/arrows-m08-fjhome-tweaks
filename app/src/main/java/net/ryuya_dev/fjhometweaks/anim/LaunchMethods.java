package net.ryuya_dev.fjhometweaks.anim;

import android.graphics.RectF;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;
import android.view.View;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;

/** 可変長引数の配列を生成しないよう、型が確定した Java の呼び出し箇所に集約する。 */
final class LaunchMethods {
    private LaunchMethods() {}

    private static final MethodHandle CORNER = transaction("setCornerRadius", SurfaceControl.class, float.class);
    private static final MethodHandle SHADOW = transaction("setShadowRadius", SurfaceControl.class, float.class);
    private static final MethodHandle MATRIX = transaction("setMatrix", SurfaceControl.class,
            float.class, float.class, float.class, float.class);
    private static final MethodHandle TIMELINE = transaction("setFrameTimelineVsync", long.class);
    private static final MethodHandle VSYNC = lookup(Choreographer.class, "getVsyncId", Choreographer.class, long.class);
    private static final MethodHandle DISPLAY = lookup(MotionEvent.class, "getDisplayId", MotionEvent.class, int.class);
    private static final MethodHandle ROOT = lookup(View.class, "getViewRootImpl", View.class, Object.class);
    private static final MethodHandle ON_DRAW = onDrawMethod();

    private static MethodHandle onDrawMethod() {
        try {
            return lookup(Class.forName("android.view.ViewRootImpl"), "applyTransactionOnDraw",
                    Object.class, boolean.class, Transaction.class);
        } catch (ClassNotFoundException ignored) {
            return null;
        }
    }

    private static MethodHandle transaction(String name, Class<?>... types) {
        return lookup(Transaction.class, name, Transaction.class, Transaction.class, types);
    }

    /** 継承元で宣言されたメソッドも受け手と戻り値を初期化時に一度だけ変換する。 */
    static MethodHandle lookup(Class<?> owner, String name, Class<?> receiver, Class<?> result,
            Class<?>... parameters) {
        try {
            Method method = owner.getMethod(name, parameters);
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method)
                    .asType(MethodType.methodType(result, receiver, parameters));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    static int displayId(MotionEvent event, int fallback) {
        if (DISPLAY == null) return fallback;
        try {
            return (int) DISPLAY.invokeExact(event);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    static void commit(Transaction transaction, Choreographer choreographer, View changed) throws Throwable {
        if (VSYNC != null && TIMELINE != null) {
            long id = (long) VSYNC.invokeExact(choreographer);
            if (id != 0L) transaction = (Transaction) TIMELINE.invokeExact(transaction, id);
        }
        if (changed != null && changed.isAttachedToWindow() && changed.getWindowVisibility() == View.VISIBLE
                && ROOT != null && ON_DRAW != null) {
            Object root = ROOT.invokeExact(changed);
            // 同期成功時はすでにマージされているため二重に適用しない。
            if (root != null && (boolean) ON_DRAW.invokeExact(root, transaction)) return;
        }
        transaction.apply();
    }

    static Transaction scale(Transaction transaction, SurfaceControl leash, float scale) throws Throwable {
        if (MATRIX == null) return transaction.setScale(leash, scale, scale);
        return (Transaction) MATRIX.invokeExact(transaction, leash, scale, 0f, 0f, scale);
    }

    static Transaction corner(Transaction transaction, SurfaceControl leash, float radius) throws Throwable {
        return CORNER == null ? transaction : (Transaction) CORNER.invokeExact(transaction, leash, radius);
    }

    static Transaction shadow(Transaction transaction, SurfaceControl leash, float radius) throws Throwable {
        return SHADOW == null ? transaction : (Transaction) SHADOW.invokeExact(transaction, leash, radius);
    }

    static void updateIcon(MethodHandle update, View icon, float alpha, RectF local,
            float progress, float corner) throws Throwable {
        update.invokeExact(icon, alpha, local, progress, 0f, corner, true);
    }
}
