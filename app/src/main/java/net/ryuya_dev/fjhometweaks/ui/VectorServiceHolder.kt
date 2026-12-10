package net.ryuya_dev.fjhometweaks.ui

import android.os.Handler
import android.os.Looper
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Vector（libxposed service）から提供される [XposedService] を
 * アプリ全体で安全に保持・配信するホルダークラス。
 */
object VectorServiceHolder {
    /** XposedService の接続状態変化を受け取るリスナー。 */
    fun interface Listener {
        fun onServiceStateChanged(service: XposedService?)
    }

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile private var currentService: XposedService? = null

    /** XposedServiceHelper にグローバルリスナーを登録する（複数回呼んでも 1 回のみ実行）。 */
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    currentService = service
                    notifyListeners(service)
                }

                override fun onServiceDied(service: XposedService) {
                    if (currentService === service) {
                        currentService = null
                    }
                    notifyListeners(null)
                }
            },
        )
    }

    /** 現在接続中の [XposedService] を返す（未接続時は null）。 */
    fun getService(): XposedService? = currentService

    /** 接続状態リスナーを登録し、現在の状態を即時通知する。 */
    fun addListener(listener: Listener) {
        listeners += listener
        listener.onServiceStateChanged(currentService)
    }

    /** 接続状態リスナーを解除する。 */
    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    private fun notifyListeners(service: XposedService?) {
        mainHandler.post {
            for (listener in listeners) {
                listener.onServiceStateChanged(service)
            }
        }
    }
}
