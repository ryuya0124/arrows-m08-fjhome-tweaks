package net.ryuya_dev.fjhometweaks.hook;

import android.app.ActivityOptions;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * FCNT 純正ランチャー（FjHome）で無効化されている AOSP Quickstep 標準の
 * アプリ起動アニメーション（QuickstepLaunch）を復活させるフック。
 *
 * <p>設定画面からの ON/OFF 変更は RemotePreferences 経由で即座に反映される。</p>
 */
public final class OpenAnimationFeatureHook implements FjHomeFeatureHook {

    private static final String TRANSITION_MANAGER_CLASS =
            "com.android.launcher3.QuickstepTransitionManager";
    private static final String ACTIVITY_OPTIONS_WRAPPER_CLASS =
            "com.android.launcher3.util.ActivityOptionsWrapper";

    private static final ThreadLocal<CaptureState> CAPTURE_STATE = new ThreadLocal<>();

    /**
     * スレッドごとの {@code getActivityLaunchOptions} 呼び出し状態と、
     * 内部で生成された RemoteAnimation 版 {@link ActivityOptions} を保持する。
     */
    private static final class CaptureState {
        int depth;
        ActivityOptions capturedRemoteOptions;
    }

    @Override
    public String getFeatureId() {
        return TweaksConfig.KEY_RESTORE_OPEN_ANIMATION;
    }

    @Override
    public void install(HookContext context) throws Throwable {
        ClassLoader classLoader = context.getClassLoader();
        Class<?> transitionManagerClass = classLoader.loadClass(TRANSITION_MANAGER_CLASS);
        Class<?> wrapperClass = classLoader.loadClass(ACTIVITY_OPTIONS_WRAPPER_CLASS);

        Field optionsField = wrapperClass.getDeclaredField("options");
        optionsField.setAccessible(true);

        Field onEndCallbackField = wrapperClass.getDeclaredField("onEndCallback");
        onEndCallbackField.setAccessible(true);

        Constructor<?> wrapperConstructor = findWrapperConstructor(wrapperClass);
        if (wrapperConstructor == null) {
            context.logError("ActivityOptionsWrapper のコンストラクタが見つかりませんでした", null);
            return;
        }

        Method launchOptionsMethod = findLaunchOptionsMethod(transitionManagerClass);
        if (launchOptionsMethod == null) {
            context.logError("QuickstepTransitionManager.getActivityLaunchOptions が見つかりませんでした", null);
            return;
        }

        List<Method> makeRemoteMethods = findMakeRemoteAnimationMethods();
        if (makeRemoteMethods.isEmpty()) {
            context.logError("ActivityOptions.makeRemoteAnimation が見つかりませんでした", null);
            return;
        }

        // getActivityLaunchOptions 実行中に生成される RemoteAnimation 版 ActivityOptions を捕捉する
        for (Method makeRemoteMethod : makeRemoteMethods) {
            context.getXposed().hook(makeRemoteMethod).intercept(chain -> {
                Object result = chain.proceed();
                CaptureState state = CAPTURE_STATE.get();
                if (state != null && state.depth > 0 && result instanceof ActivityOptions) {
                    state.capturedRemoteOptions = (ActivityOptions) result;
                }
                return result;
            });
        }

        // 機能が有効な場合のみ、ClipReveal に差し替えられた戻り値を RemoteAnimation 版へ復元する
        context.getXposed().hook(launchOptionsMethod).intercept(chain -> {
            if (!context.isEnabled(
                    TweaksConfig.KEY_RESTORE_OPEN_ANIMATION,
                    TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION
            )) {
                return chain.proceed();
            }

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
                        context.logWarn(
                                "ActivityOptionsWrapper の差し替えに失敗したため元の結果を使用します",
                                replaceError
                        );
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

        context.logInfo(
                "起動アニメーション復活フックを有効化しました (makeRemoteAnimation="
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
