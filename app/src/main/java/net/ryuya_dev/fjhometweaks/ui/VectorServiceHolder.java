package net.ryuya_dev.fjhometweaks.ui;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Vector（libxposed service）から提供される {@link XposedService} を
 * アプリ全体で安全に保持・配信するホルダークラス。
 */
public final class VectorServiceHolder {

    /** XposedService の接続状態変化を受け取るリスナー。 */
    public interface Listener {
        void onServiceStateChanged(XposedService service);
    }

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArraySet<Listener> LISTENERS = new CopyOnWriteArraySet<>();

    private static volatile XposedService currentService;

    private VectorServiceHolder() {
    }

    /** XposedServiceHelper にグローバルリスナーを登録する（複数回呼んでも 1 回のみ実行）。 */
    public static void initialize() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService service) {
                currentService = service;
                notifyListeners(service);
            }

            @Override
            public void onServiceDied(XposedService service) {
                if (currentService == service) {
                    currentService = null;
                }
                notifyListeners(null);
            }
        });
    }

    /** 現在接続中の {@link XposedService} を返す（未接続時は null）。 */
    public static XposedService getService() {
        return currentService;
    }

    /** 接続状態リスナーを登録し、現在の状態を即時通知する。 */
    public static void addListener(Listener listener) {
        LISTENERS.add(listener);
        listener.onServiceStateChanged(currentService);
    }

    /** 接続状態リスナーを解除する。 */
    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    private static void notifyListeners(XposedService service) {
        MAIN_HANDLER.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onServiceStateChanged(service);
            }
        });
    }
}
