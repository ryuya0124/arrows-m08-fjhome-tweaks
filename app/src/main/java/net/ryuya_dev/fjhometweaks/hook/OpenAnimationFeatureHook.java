package net.ryuya_dev.fjhometweaks.hook;

import android.app.ActivityOptions;
import android.view.View;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;
import org.luckypray.dexkit.wrap.DexMethod;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * FCNT 純正ランチャー（FjHome）で無効化されている AOSP Quickstep 標準の
 * アプリ起動アニメーション（QuickstepLaunch）を復活させるフック。
 *
 * <p>DexKit により {@code ActivityOptions.makeRemoteAnimation} と
 * {@code ActivityOptions.makeClipRevealAnimation} の両方を呼び出すメソッドを
 * バイトコード構造から自動特定し、戻り値型ラッパーのフィールドおよびコンストラクタも
 * 型ベースで解決するため、将来の OS アップデートや R8 難読化にも耐性を持つ。</p>
 */
public final class OpenAnimationFeatureHook implements FjHomeFeatureHook {

    private static final String BINDING_LAUNCH_METHOD = "launch_method";

    private static final String FALLBACK_TRANSITION_MANAGER_CLASS =
            "com.android.launcher3.QuickstepTransitionManager";
    private static final String FALLBACK_METHOD_NAME = "getActivityLaunchOptions";

    /** 実行時例外が連続した際に本機能のみ自動停止するサーキットブレーカー閾値 */
    private static final int MAX_CONSECUTIVE_RUNTIME_ERRORS = 5;

    private static final ThreadLocal<CaptureState> CAPTURE_STATE = new ThreadLocal<>();

    private final AtomicBoolean installed = new AtomicBoolean(false);
    private final AtomicInteger consecutiveErrors = new AtomicInteger(0);
    private volatile boolean circuitBroken;

    /** スレッドごとの呼び出し深さと捕捉した RemoteAnimation 版 ActivityOptions を保持する。 */
    private static final class CaptureState {
        int depth;
        ActivityOptions capturedRemoteOptions;
    }

    /** 型ベースで解決した ActivityOptionsWrapper の構築メタデータ。 */
    private static final class WrapperBinding {
        final Class<?> wrapperClass;
        final Field optionsField;
        final Field callbackField;
        final Constructor<?> constructor;
        final int optionsParamIndex;

        WrapperBinding(
                Class<?> wrapperClass,
                Field optionsField,
                Field callbackField,
                Constructor<?> constructor,
                int optionsParamIndex
        ) {
            this.wrapperClass = wrapperClass;
            this.optionsField = optionsField;
            this.callbackField = callbackField;
            this.constructor = constructor;
            this.optionsParamIndex = optionsParamIndex;
        }

        Object replaceOptions(Object originalWrapper, ActivityOptions remoteOptions) throws Throwable {
            Object currentOptions = optionsField.get(originalWrapper);
            if (currentOptions == remoteOptions) {
                return originalWrapper;
            }
            Object callback = callbackField.get(originalWrapper);
            if (optionsParamIndex == 0) {
                return constructor.newInstance(remoteOptions, callback);
            }
            return constructor.newInstance(callback, remoteOptions);
        }
    }

    @Override
    public String getFeatureId() {
        return TweaksConfig.KEY_RESTORE_OPEN_ANIMATION;
    }

    @Override
    public Map<String, String> scanDexBindings(DexKitBridge bridge) {
        // 第 1 候補: "QuickstepLaunch" 文字列 + makeRemoteAnimation + makeClipRevealAnimation
        MethodDataList primaryHits = bridge.findMethod(
                FindMethod.create().matcher(
                        MethodMatcher.create()
                                .addEqString("QuickstepLaunch")
                                .addInvoke(
                                        MethodMatcher.create()
                                                .declaredClass(ActivityOptions.class)
                                                .name("makeRemoteAnimation")
                                )
                                .addInvoke(
                                        MethodMatcher.create()
                                                .declaredClass(ActivityOptions.class)
                                                .name("makeClipRevealAnimation")
                                )
                )
        );
        MethodData matched = selectBestCandidate(primaryHits);

        // 第 2 候補: 文字列が変更されても 2 つのフレームワーク呼び出しの組み合わせから特定
        if (matched == null) {
            MethodDataList fallbackHits = bridge.findMethod(
                    FindMethod.create().matcher(
                            MethodMatcher.create()
                                    .addInvoke(
                                            MethodMatcher.create()
                                                    .declaredClass(ActivityOptions.class)
                                                    .name("makeRemoteAnimation")
                                    )
                                    .addInvoke(
                                            MethodMatcher.create()
                                                    .declaredClass(ActivityOptions.class)
                                                    .name("makeClipRevealAnimation")
                                    )
                    )
            );
            matched = selectBestCandidate(fallbackHits);
        }

        if (matched == null) {
            return null;
        }
        return Collections.singletonMap(BINDING_LAUNCH_METHOD, matched.getDescriptor());
    }

    @Override
    public boolean install(HookContext context, Map<String, String> dexBindings) throws Throwable {
        if (!installed.compareAndSet(false, true)) {
            return true;
        }

        ClassLoader classLoader = context.getClassLoader();
        Method launchOptionsMethod = resolveFromDexBinding(classLoader, dexBindings, context);
        boolean usedDexKit = (launchOptionsMethod != null);

        if (launchOptionsMethod == null) {
            launchOptionsMethod = resolveByFallbackReflection(classLoader);
        }
        if (launchOptionsMethod == null) {
            installed.set(false);
            context.logError("起動オプション取得メソッドを解決できませんでした", null);
            return false;
        }

        WrapperBinding wrapperBinding = resolveWrapperBinding(launchOptionsMethod.getReturnType());
        if (wrapperBinding == null) {
            installed.set(false);
            context.logError(
                    "戻り値ラッパー型 (" + launchOptionsMethod.getReturnType().getName()
                            + ") の構造を解決できませんでした",
                    null
            );
            return false;
        }

        List<Method> makeRemoteMethods = findMakeRemoteAnimationMethods();
        if (makeRemoteMethods.isEmpty()) {
            installed.set(false);
            context.logError("ActivityOptions.makeRemoteAnimation が見つかりませんでした", null);
            return false;
        }

        // getActivityLaunchOptions 実行中に生成される RemoteAnimation 版 ActivityOptions を捕捉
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

        // ClipReveal へ差し替えられた戻り値を、捕捉済みの RemoteAnimation 版へ安全に差し戻す
        context.getXposed().hook(launchOptionsMethod).intercept(chain -> {
            if (circuitBroken || !context.isEnabled(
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
                        && wrapperBinding.wrapperClass.isInstance(originalResult)) {
                    try {
                        Object replaced = wrapperBinding.replaceOptions(originalResult, remoteOptions);
                        consecutiveErrors.set(0);
                        return replaced;
                    } catch (Throwable replaceError) {
                        int errors = consecutiveErrors.incrementAndGet();
                        context.logWarn(
                                "ActivityOptionsWrapper の差し替えに失敗しました (" + errors + "/"
                                        + MAX_CONSECUTIVE_RUNTIME_ERRORS + ")",
                                replaceError
                        );
                        if (errors >= MAX_CONSECUTIVE_RUNTIME_ERRORS) {
                            circuitBroken = true;
                            context.logError(
                                    "連続エラー上限に達したため起動アニメーション復活フックを自動停止しました",
                                    null
                            );
                        }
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
                "起動アニメーション復活フックを有効化しました (source="
                        + (usedDexKit ? "dexkit" : "reflection")
                        + ", target=" + launchOptionsMethod.getDeclaringClass().getName()
                        + "#" + launchOptionsMethod.getName()
                        + ", makeRemote=" + makeRemoteMethods.size() + "件)"
        );
        return true;
    }

    /** DexKit 候補一覧から戻り値が非 void の最適メソッドを選択する。 */
    private static MethodData selectBestCandidate(MethodDataList list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        for (MethodData data : list) {
            if (data.isMethod() && !"void".equals(data.getReturnTypeName())) {
                return data;
            }
        }
        return null;
    }

    /** キャッシュ・DexKit ディスクリプタから対象メソッドを復元する。 */
    private static Method resolveFromDexBinding(
            ClassLoader classLoader,
            Map<String, String> dexBindings,
            HookContext context
    ) {
        if (dexBindings == null) {
            return null;
        }
        String descriptor = dexBindings.get(BINDING_LAUNCH_METHOD);
        if (descriptor == null || descriptor.isEmpty()) {
            return null;
        }
        try {
            Method method = new DexMethod(descriptor).getMethodInstance(classLoader);
            method.setAccessible(true);
            return method;
        } catch (Throwable error) {
            context.logWarn("DexKit バインディングの復元に失敗したためフォールバックします: " + descriptor, error);
            return null;
        }
    }

    /** DexKit 利用不可環境向けの直接リフレクションフォールバック。 */
    private static Method resolveByFallbackReflection(ClassLoader classLoader) {
        try {
            Class<?> clazz = classLoader.loadClass(FALLBACK_TRANSITION_MANAGER_CLASS);
            for (Method method : clazz.getDeclaredMethods()) {
                if (!FALLBACK_METHOD_NAME.equals(method.getName())) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 2 && View.class.isAssignableFrom(params[0])) {
                    method.setAccessible(true);
                    return method;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 戻り値ラッパー型から {@link ActivityOptions} フィールド・もう片方のコールバックフィールド・
     * 2 引数コンストラクタをフィールド名に一切依存せず型ベースで解決する。
     */
    private static WrapperBinding resolveWrapperBinding(Class<?> wrapperClass) {
        if (wrapperClass == null || wrapperClass == void.class || wrapperClass.isPrimitive()) {
            return null;
        }
        Field optionsField = null;
        for (Field field : wrapperClass.getDeclaredFields()) {
            if (field.getType() == ActivityOptions.class) {
                field.setAccessible(true);
                optionsField = field;
                break;
            }
        }
        if (optionsField == null) {
            return null;
        }

        for (Constructor<?> ctor : wrapperClass.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length != 2) {
                continue;
            }
            int optionsIdx = -1;
            Class<?> otherType = null;
            if (params[0] == ActivityOptions.class) {
                optionsIdx = 0;
                otherType = params[1];
            } else if (params[1] == ActivityOptions.class) {
                optionsIdx = 1;
                otherType = params[0];
            }
            if (optionsIdx < 0) {
                continue;
            }

            Field callbackField = null;
            for (Field field : wrapperClass.getDeclaredFields()) {
                if (field.equals(optionsField)) {
                    continue;
                }
                if (otherType.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    callbackField = field;
                    break;
                }
            }
            if (callbackField != null) {
                ctor.setAccessible(true);
                return new WrapperBinding(wrapperClass, optionsField, callbackField, ctor, optionsIdx);
            }
        }
        return null;
    }

    /** {@link ActivityOptions} の {@code makeRemoteAnimation} 全オーバーロードを検索する。 */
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
