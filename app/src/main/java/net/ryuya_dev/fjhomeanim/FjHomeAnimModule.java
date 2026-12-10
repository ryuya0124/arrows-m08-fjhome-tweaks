package net.ryuya_dev.fjhomeanim;

import android.app.ActivityOptions;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

/**
 * FCNT 純正ランチャー（FjHome）で無効化されている AOSP Quickstep の
 * アプリ起動アニメーション（QuickstepLaunch）を復活させる Vector モジュール。
 *
 * <p>FjHome の {@code QuickstepTransitionManager.getActivityLaunchOptions} は、
 * 内部で AOSP 標準の {@code ActivityOptions.makeRemoteAnimation(...)} を構築して
 * リスナーや LaunchCookie まで設定した直後に、履歴以外からの起動時のみ
 * {@code makeClipRevealAnimation(...)} へ差し替えて返却している。
 * 本モジュールはその直前に生成された RemoteAnimation 版の {@code ActivityOptions} を
 * スレッドローカルで捕捉し、元の {@code ActivityOptionsWrapper} へ復元して返す。</p>
 */
public final class FjHomeAnimModule extends XposedModule {

    private static final String TAG = "FjHomeAnimFix";
    private static final String TARGET_PACKAGE = "com.fujitsu.mobile_phone.fjhome";
    private static final String TRANSITION_MANAGER_CLASS =
            "com.android.launcher3.QuickstepTransitionManager";
    private static final String ACTIVITY_OPTIONS_WRAPPER_CLASS =
            "com.android.launcher3.util.ActivityOptionsWrapper";

    private static final AtomicBoolean HOOK_INSTALLED = new AtomicBoolean(false);
    private static final ThreadLocal<CaptureState> CAPTURE_STATE = new ThreadLocal<>();

    /**
     * スレッドごとの {@code getActivityLaunchOptions} 呼び出し状態と、
     * 内部で生成された RemoteAnimation 版 {@link ActivityOptions} を保持する。
     */
    private static final class CaptureState {
        int depth;
        ActivityOptions capturedRemoteOptions;
    }

    public FjHomeAnimModule() {
        super();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (!HOOK_INSTALLED.compareAndSet(false, true)) {
            return;
        }

        ClassLoader classLoader = param.getClassLoader();
        if (classLoader == null) {
            log(Log.WARN, TAG, "FjHome の ClassLoader を取得できなかったためフックを中止しました");
            HOOK_INSTALLED.set(false);
            return;
        }

        try {
            installHooks(classLoader);
        } catch (Throwable throwable) {
            HOOK_INSTALLED.set(false);
            log(Log.ERROR, TAG, "FjHome 起動アニメーションフックの初期化に失敗しました", throwable);
        }
    }

    /**
     * {@code ActivityOptions.makeRemoteAnimation} と
     * {@code QuickstepTransitionManager.getActivityLaunchOptions} にフックを登録する。
     *
     * @param classLoader FjHome アプリの ClassLoader
     */
    private void installHooks(ClassLoader classLoader) throws Throwable {
        Class<?> transitionManagerClass = classLoader.loadClass(TRANSITION_MANAGER_CLASS);
        Class<?> wrapperClass = classLoader.loadClass(ACTIVITY_OPTIONS_WRAPPER_CLASS);

        Field optionsField = wrapperClass.getDeclaredField("options");
        optionsField.setAccessible(true);

        Field onEndCallbackField = wrapperClass.getDeclaredField("onEndCallback");
        onEndCallbackField.setAccessible(true);

        Constructor<?> wrapperConstructor = findWrapperConstructor(wrapperClass);
        if (wrapperConstructor == null) {
            log(Log.ERROR, TAG, "ActivityOptionsWrapper のコンストラクタが見つかりませんでした");
            return;
        }

        Method launchOptionsMethod = findLaunchOptionsMethod(transitionManagerClass);
        if (launchOptionsMethod == null) {
            log(Log.ERROR, TAG, "QuickstepTransitionManager.getActivityLaunchOptions が見つかりませんでした");
            return;
        }

        List<Method> makeRemoteMethods = findMakeRemoteAnimationMethods();
        if (makeRemoteMethods.isEmpty()) {
            log(Log.ERROR, TAG, "ActivityOptions.makeRemoteAnimation が見つかりませんでした");
            return;
        }

        // getActivityLaunchOptions 実行中に生成される RemoteAnimation 版 ActivityOptions を捕捉する
        for (Method makeRemoteMethod : makeRemoteMethods) {
            hook(makeRemoteMethod).intercept(chain -> {
                Object result = chain.proceed();
                CaptureState state = CAPTURE_STATE.get();
                if (state != null && state.depth > 0 && result instanceof ActivityOptions) {
                    state.capturedRemoteOptions = (ActivityOptions) result;
                }
                return result;
            });
        }

        // ClipReveal に差し替えられた戻り値を、捕捉済みの RemoteAnimation 版 ActivityOptions に差し戻す
        hook(launchOptionsMethod).intercept(chain -> {
            CaptureState state = CAPTURE_STATE.get();
            boolean isOuterCall = (state == null);
            if (isOuterCall) {
                state = new CaptureState();
                CAPTURE_STATE.set(state);
            }

            state.depth++;
            ActivityOptions previousCaptured = state.capturedRemoteOptions;
            state.capturedRemoteOptions = null;

            try {
                Object originalResult = chain.proceed();
                ActivityOptions remoteOptions = state.capturedRemoteOptions;

                if (originalResult != null
                        && remoteOptions != null
                        && wrapperClass.isInstance(originalResult)) {
                    try {
                        Object currentOptions = optionsField.get(originalResult);
                        if (currentOptions != remoteOptions) {
                            Object onEndCallback = onEndCallbackField.get(originalResult);
                            return wrapperConstructor.newInstance(remoteOptions, onEndCallback);
                        }
                    } catch (Throwable replaceError) {
                        log(Log.WARN, TAG, "ActivityOptionsWrapper の差し替えに失敗したため元の結果を使用します", replaceError);
                    }
                }
                return originalResult;
            } finally {
                state.depth--;
                state.capturedRemoteOptions = previousCaptured;
                if (isOuterCall) {
                    CAPTURE_STATE.remove();
                }
            }
        });

        log(
                Log.INFO,
                TAG,
                "FjHome 起動アニメーション復活フックを有効化しました (makeRemoteAnimation="
                        + makeRemoteMethods.size()
                        + "件)"
        );
    }

    /**
     * {@code ActivityOptionsWrapper(ActivityOptions, RunnableList)} コンストラクタを検索する。
     */
    private static Constructor<?> findWrapperConstructor(Class<?> wrapperClass) {
        for (Constructor<?> constructor : wrapperClass.getDeclaredConstructors()) {
            Class<?>[] parameterTypes = constructor.getParameterTypes();
            if (parameterTypes.length == 2 && parameterTypes[0] == ActivityOptions.class) {
                constructor.setAccessible(true);
                return constructor;
            }
        }
        return null;
    }

    /**
     * {@code QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)} を検索する。
     */
    private static Method findLaunchOptionsMethod(Class<?> transitionManagerClass) {
        for (Method method : transitionManagerClass.getDeclaredMethods()) {
            if (!"getActivityLaunchOptions".equals(method.getName())) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length == 2 && View.class.isAssignableFrom(parameterTypes[0])) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    /**
     * {@link ActivityOptions} に宣言されている {@code makeRemoteAnimation} の全オーバーロードを検索する。
     */
    private static List<Method> findMakeRemoteAnimationMethods() {
        List<Method> methods = new ArrayList<>();
        for (Method method : ActivityOptions.class.getDeclaredMethods()) {
            if ("makeRemoteAnimation".equals(method.getName())) {
                method.setAccessible(true);
                methods.add(method);
            }
        }
        return methods;
    }
}
