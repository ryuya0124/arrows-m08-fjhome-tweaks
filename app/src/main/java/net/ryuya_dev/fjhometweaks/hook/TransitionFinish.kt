package net.ryuya_dev.fjhometweaks.hook

import java.util.concurrent.atomic.AtomicBoolean

/** 終了処理とその完了コールバックがともに失敗しても、純正の終了処理は一度だけ呼ぶ。 */
internal class TransitionFinish(
    private val original: () -> Unit,
    private val report: (Throwable) -> Unit,
) {
    private val attempted = AtomicBoolean()

    fun run(action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            if (attempted.compareAndSet(false, true)) {
                runCatching(original).onFailure(report)
            }
            report(error)
        }
    }
}
