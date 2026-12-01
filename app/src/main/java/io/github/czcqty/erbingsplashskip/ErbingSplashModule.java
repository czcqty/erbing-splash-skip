package io.github.czcqty.erbingsplashskip;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.HookFailedError;

public final class ErbingSplashModule extends XposedModule {
    private static final String TAG = "ErbingSplashSkip";
    private static final String TARGET_PACKAGE = "com.diershoubing.erbing";
    private static final String LAUNCH_ACTIVITY = TARGET_PACKAGE + ".activity.VersionActivity";
    private static final String MAIN_ACTIVITY = TARGET_PACKAGE + ".activity.MainReActivity";
    private static final String BASE_ACTIVITY = TARGET_PACKAGE + ".erbingbase.activity.base.BaseActivity";
    private static final String BASE_ACTIVITY_HANDLER = BASE_ACTIVITY + "$SubHandler";
    private static final String PANGLE_UTILS = TARGET_PACKAGE + ".model.utils.ad.TT.TTUtils";
    private static final String PANGLE_SKIP_ENTRY = "tt_splash_skip_btn";
    private static final long TARGET_VERSION_CODE = 185;

    // Resource IDs from activity_main_re in the supported APK.
    private static final int MAIN_CONTENT_ID = 0x7f0a026a;
    private static final int SPLASH_ID = 0x7f0a07ad;
    private static final int SKIP_ID = 0x7f0a078c;
    private static final int PANGLE_CONTAINER_ID = 0x7f0a01bb;
    private static final int HOME_CONTENT_ID = 0x7f0a070e;
    private static final int HOME_PAGES_ID = 0x7f0a06b3;
    private static final int TOOLBAR_ID = 0x7f0a086b;
    private static final int TOP_TABS_ID = 0x7f0a0812;
    private static final int LOADING_BACKGROUND_ID = 0x7f0803fb;
    private static final int SPLASH_EXIT_MESSAGE = 27;
    private static final long ORIGINAL_SPLASH_EXIT_DELAY_MS = 4_000;
    private static final long SPLASH_EXIT_DELAY_MS = 250;
    private static final long SPLASH_EXIT_SCHEDULING_SLACK_MS = 100;
    private static final long HOME_LAYOUT_SETTLE_MS = 150;

    private final Set<ViewGroup> maskedSplashes = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Activity> coveredActivities = Collections.newSetFromMap(new WeakHashMap<>());
    private final Set<Activity> blockedGestures = Collections.newSetFromMap(new WeakHashMap<>());
    private final AtomicLong splashAdGateCalledAt = new AtomicLong(-1);
    private boolean targetProcess;
    private boolean startupTouchHookInstalled;
    private boolean splashAdGateInstalled;
    private boolean splashExitHookInstalled;
    private Boolean supportedVersion;
    private long processStartedAt;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        targetProcess = TARGET_PACKAGE.equals(param.getProcessName());
        if (targetProcess) {
            processStartedAt = SystemClock.uptimeMillis();
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!targetProcess || !param.isFirstPackage()
                || !TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        HookHandle touchHook = null;
        try {
            touchHook = hook(ViewGroup.class.getMethod("dispatchTouchEvent", MotionEvent.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ViewGroup group = (ViewGroup) chain.getThisObject();
                        if (group.getId() == SPLASH_ID && maskedSplashes.contains(group)) {
                            // Let the parent offer the gesture to the homepage underneath.
                            return false;
                        }
                        return chain.proceed();
                    });

            // The Activity instance is available here even when the app loads its code at runtime.
            hook(Instrumentation.class.getMethod("callActivityOnCreate", Activity.class, Bundle.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Activity activity = (Activity) chain.getArg(0);
                        String activityName = activity.getClass().getName();
                        if (LAUNCH_ACTIVITY.equals(activityName) || MAIN_ACTIVITY.equals(activityName)) {
                            tryInstallSplashAdGate(activity);
                        }
                        Object result = chain.proceed();
                        if (MAIN_ACTIVITY.equals(activityName)) {
                            watchSplash(activity);
                        }
                        return result;
                    });
        } catch (NoSuchMethodException | HookFailedError | RuntimeException e) {
            if (touchHook != null) {
                touchHook.unhook();
            }
            log(Log.WARN, TAG, "Could not install splash hooks", e);
            return;
        }
        log(Log.INFO, TAG, "Splash activity and touch hooks installed");

        try {
            hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        tryInstallSplashAdGate((Application) chain.getArg(0));
                        return chain.proceed();
                    });
        } catch (NoSuchMethodException | HookFailedError | RuntimeException e) {
            log(Log.WARN, TAG, "Could not install the application startup hook", e);
        }
    }

    private boolean isSupportedVersion(Context context) throws PackageManager.NameNotFoundException {
        if (supportedVersion == null) {
            long version = context.getPackageManager()
                    .getPackageInfo(TARGET_PACKAGE, PackageManager.PackageInfoFlags.of(0))
                    .getLongVersionCode();
            supportedVersion = version == TARGET_VERSION_CODE;
            if (!supportedVersion) {
                log(Log.INFO, TAG, "Unsupported Erbing versionCode " + version);
            }
        }
        return supportedVersion;
    }

    private void tryInstallSplashAdGate(Context context) {
        if (splashAdGateInstalled) {
            return;
        }
        try {
            if (!isSupportedVersion(context)) {
                return;
            }
            // ErBing.kt in hujiayucc/Fuck-AD identifies the app's splash-only predicate.
            ClassLoader loader = context.getClassLoader();
            Class<?> utils = Class.forName(PANGLE_UTILS, false, loader);
            for (Method method : utils.getDeclaredMethods()) {
                if (method.getName().equals("isDisplaySplashAd") && method.getReturnType() == boolean.class) {
                    hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        long now = SystemClock.uptimeMillis();
                        if (splashAdGateCalledAt.compareAndSet(-1, now)) {
                            log(Log.INFO, TAG, "Pangle splash predicate used at processMs="
                                    + (now - processStartedAt));
                        }
                        return false;
                    });
                    splashAdGateInstalled = true;
                }
            }
            if (splashAdGateInstalled) {
                log(Log.INFO, TAG, "Pangle splash predicate hook installed");
            }
        } catch (ClassNotFoundException ignored) {
            // The business DEX may become available by the next Activity's onCreate.
        } catch (PackageManager.NameNotFoundException | HookFailedError | LinkageError | RuntimeException e) {
            log(Log.WARN, TAG, "Could not hook the Pangle splash predicate", e);
        }
    }

    private void watchSplash(Activity activity) {
        try {
            if (!isSupportedVersion(activity)) {
                return;
            }

            Resources resources = activity.getResources();
            if (!(TARGET_PACKAGE + ":id/splashV").equals(resources.getResourceName(SPLASH_ID))
                    || !(TARGET_PACKAGE + ":id/skip").equals(resources.getResourceName(SKIP_ID))
                    || !(TARGET_PACKAGE + ":id/containerV").equals(resources.getResourceName(PANGLE_CONTAINER_ID))
                    || !(TARGET_PACKAGE + ":drawable/loading_background")
                            .equals(resources.getResourceName(LOADING_BACKGROUND_ID))) {
                log(Log.WARN, TAG, "Splash resource names did not match");
                return;
            }

            tryInstallSplashAdGate(activity);
            if (!splashAdGateInstalled) {
                log(Log.INFO, TAG, "Pangle splash predicate unavailable at MainReActivity");
            } else {
                tryInstallSplashExitHook();
            }
            installStartupTouchHook(activity);
            new SplashController(activity).start();
        } catch (PackageManager.NameNotFoundException | NoSuchMethodException | HookFailedError
                 | RuntimeException e) {
            log(Log.WARN, TAG, "Could not prepare Erbing startup cover", e);
        }
    }

    private void tryInstallSplashExitHook() {
        if (splashExitHookInstalled) {
            return;
        }
        try {
            Method enqueue = Handler.class.getMethod("sendMessageAtTime", Message.class, long.class);
            hook(enqueue).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Handler handler = (Handler) chain.getThisObject();
                if (Looper.myLooper() != Looper.getMainLooper() || coveredActivities.isEmpty()
                        || !BASE_ACTIVITY_HANDLER.equals(handler.getClass().getName())
                        || splashAdGateCalledAt.get() < 0) {
                    return chain.proceed();
                }
                Message message = (Message) chain.getArg(0);
                long dueAt = (long) chain.getArg(1);
                long now = SystemClock.uptimeMillis();
                long delay = dueAt - now;
                if (message.what != SPLASH_EXIT_MESSAGE || message.getCallback() != null
                        || delay > ORIGINAL_SPLASH_EXIT_DELAY_MS
                        || delay < ORIGINAL_SPLASH_EXIT_DELAY_MS - SPLASH_EXIT_SCHEDULING_SLACK_MS
                        || !isSplashLoadCallback()) {
                    return chain.proceed();
                }
                long shortenedDueAt = Math.max(now, dueAt - ORIGINAL_SPLASH_EXIT_DELAY_MS + SPLASH_EXIT_DELAY_MS);
                log(Log.INFO, TAG, "Native splash exit delay shortened from " + ORIGINAL_SPLASH_EXIT_DELAY_MS
                        + "ms to " + SPLASH_EXIT_DELAY_MS + "ms");
                return chain.proceed(new Object[]{message, shortenedDueAt});
            });
            splashExitHookInstalled = true;
        } catch (NoSuchMethodException | LinkageError | HookFailedError | RuntimeException e) {
            log(Log.WARN, TAG, "Could not shorten the native splash exit delay", e);
        }
    }

    private static boolean isSplashLoadCallback() {
        // Both observed posts of message 27 originate in loadedSplashAd, one through displayAd.
        boolean calledByBaseActivity = false;
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            if (BASE_ACTIVITY.equals(frame.getClassName()) && "sendMessageDelay".equals(frame.getMethodName())) {
                calledByBaseActivity = true;
            }
            if (MAIN_ACTIVITY.equals(frame.getClassName()) && "loadedSplashAd".equals(frame.getMethodName())) {
                return calledByBaseActivity;
            }
        }
        return false;
    }

    private void installStartupTouchHook(Activity activity) throws NoSuchMethodException {
        if (startupTouchHookInstalled) {
            return;
        }

        // Intercept before the app's own Activity-level handlers, including any override.
        hook(activity.getClass().getMethod("dispatchTouchEvent", MotionEvent.class))
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Activity receiving = (Activity) chain.getThisObject();
                    boolean covered = coveredActivities.contains(receiving);
                    if (!covered && !blockedGestures.contains(receiving)) {
                        return chain.proceed();
                    }

                    MotionEvent event = (MotionEvent) chain.getArg(0);
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN -> {
                            if (!covered) {
                                blockedGestures.remove(receiving);
                                return chain.proceed();
                            }
                            blockedGestures.add(receiving);
                        }
                        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> blockedGestures.remove(receiving);
                        default -> { }
                    }
                    return true;
                });
        startupTouchHookInstalled = true;
    }

    private record NavigationBounds(View view, int left, int top, int width, int height) { }

    private record HomeLayout(int width, int height, int topInset, NavigationBounds toolbar,
                              NavigationBounds tabs) { }

    private record SkipButton(View view, String source) { }

    private final class SplashController implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        private final Activity activity;
        private final View decor;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final Drawable cover;
        private final long coverStartedAt = SystemClock.uptimeMillis();
        private final Runnable recheckHome;
        private final Runnable skipReadySplash = this::skipReadySplash;
        private final int[] navigationLocation = new int[2];
        private final Rect skipBounds = new Rect();
        private ViewGroup splash;
        private boolean coverVisible;
        private long skipAttemptedAt = -1;
        private String skipSource = "none";
        private boolean skipHandled;
        private long nativeSplashEndedAt = -1;
        private HomeLayout previousLayout;
        private long layoutStableSince;

        private SplashController(Activity activity) {
            this.activity = activity;
            this.decor = activity.getWindow().getDecorView();
            this.cover = activity.getDrawable(LOADING_BACKGROUND_ID).mutate();
            this.recheckHome = decor::postInvalidateOnAnimation;
        }

        private void start() {
            try {
                // The overlay draws above the existing content without joining its layout.
                maskSplash();
                coverVisible = true;
                coveredActivities.add(activity);
                decor.getOverlay().add(cover);
                decor.getViewTreeObserver().addOnPreDrawListener(this);
                decor.addOnAttachStateChangeListener(this);
            } catch (RuntimeException e) {
                stop();
                throw e;
            }
        }

        @Override
        public boolean onPreDraw() {
            try {
                maskSplash();
                if (coverVisible) {
                    cover.setBounds(0, 0, decor.getWidth(), decor.getHeight());
                    maybeRevealHome();
                }
            } catch (RuntimeException e) {
                stop();
                log(Log.WARN, TAG, "Startup cover stopped after a UI error", e);
            }
            return true;
        }

        private void maybeRevealHome() {
            long now = SystemClock.uptimeMillis();
            if (isNativeSplashVisible()) {
                if (nativeSplashEndedAt >= 0) {
                    nativeSplashEndedAt = -1;
                    previousLayout = null;
                    handler.removeCallbacks(recheckHome);
                }
                if (skipAttemptedAt < 0 && findReadySkip() != null) {
                    // Run the native click outside the current drawing traversal.
                    handler.removeCallbacks(skipReadySplash);
                    handler.post(skipReadySplash);
                }
                return;
            }

            if (nativeSplashEndedAt < 0) {
                nativeSplashEndedAt = now;
                previousLayout = null;
                handler.removeCallbacks(skipReadySplash);
                handler.removeCallbacks(recheckHome);
                log(Log.INFO, TAG, "Native splash ended at coverMs=" + (now - coverStartedAt));
            }
            if (isLayoutStable(readHomeLayout(findHome()), now)) {
                revealHome(now);
            }
        }

        private boolean isLayoutStable(HomeLayout layout, long now) {
            if (layout == null) {
                previousLayout = null;
                return false;
            }
            if (!layout.equals(previousLayout)) {
                previousLayout = layout;
                layoutStableSince = now;
                handler.removeCallbacks(recheckHome);
                handler.postDelayed(recheckHome, HOME_LAYOUT_SETTLE_MS);
                return false;
            }
            return now - layoutStableSince >= HOME_LAYOUT_SETTLE_MS;
        }

        private boolean isNativeSplashVisible() {
            return splash != null && splash.isShown() && splash.getAlpha() > 0f;
        }

        private View findHome() {
            View main = decor.findViewById(MAIN_CONTENT_ID);
            return main == null ? null : main.findViewById(HOME_CONTENT_ID);
        }

        private SkipButton findReadySkip() {
            if (!activity.hasWindowFocus() || !isNativeSplashVisible()) {
                return null;
            }
            View container = splash.findViewById(PANGLE_CONTAINER_ID);
            if (isLaidOutAndVisible(container)) {
                View pangleSkip = findPangleSkip(container);
                if (pangleSkip != null) {
                    return new SkipButton(pangleSkip, "pangle");
                }
            }
            View skip = splash.findViewById(SKIP_ID);
            return isClickReady(skip) ? new SkipButton(skip, "erbing") : null;
        }

        private View findPangleSkip(View view) {
            if (!view.isShown() || view.getAlpha() <= 0f) {
                return null;
            }
            if (view.getId() != View.NO_ID && isClickReady(view)) {
                try {
                    if (PANGLE_SKIP_ENTRY.equals(view.getResources().getResourceEntryName(view.getId()))) {
                        return view;
                    }
                } catch (Resources.NotFoundException ignored) {
                    // The SDK also uses generated view IDs that have no resource entry.
                }
            }
            if (view instanceof ViewGroup group) {
                for (int i = 0; i < group.getChildCount(); i++) {
                    View skip = findPangleSkip(group.getChildAt(i));
                    if (skip != null) {
                        return skip;
                    }
                }
            }
            return null;
        }

        private boolean isClickReady(View view) {
            return isLaidOutAndVisible(view) && view.getAlpha() > 0f && view.isEnabled()
                    && view.isClickable() && view.hasOnClickListeners() && view.getGlobalVisibleRect(skipBounds);
        }

        private void skipReadySplash() {
            if (!coverVisible || skipAttemptedAt >= 0 || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            try {
                SkipButton skip = findReadySkip();
                if (skip == null) {
                    return;
                }
                skipAttemptedAt = SystemClock.uptimeMillis();
                skipSource = skip.source();
                skipHandled = skip.view().performClick();
                log(Log.INFO, TAG, "Native skip source=" + skipSource + " handled=" + skipHandled
                        + " at coverMs=" + (skipAttemptedAt - coverStartedAt));
                decor.postInvalidateOnAnimation();
            } catch (RuntimeException e) {
                skipAttemptedAt = SystemClock.uptimeMillis();
                log(Log.WARN, TAG, "Native startup skip failed", e);
            }
        }

        private void revealHome(long now) {
            removeCover();
            long adGateAt = splashAdGateCalledAt.get();
            log(Log.INFO, TAG, "Startup cover released (layout settled)"
                    + " processToMainMs=" + (coverStartedAt - processStartedAt)
                    + " nativeSplashMs=" + (nativeSplashEndedAt - coverStartedAt)
                    + " layoutWaitMs=" + (now - nativeSplashEndedAt)
                    + " adGateFromProcessMs=" + (adGateAt < 0 ? -1 : adGateAt - processStartedAt)
                    + " skipAtMs=" + (skipAttemptedAt < 0 ? -1 : skipAttemptedAt - coverStartedAt)
                    + " skipSource=" + skipSource
                    + " skipHandled=" + skipHandled);
        }

        private HomeLayout readHomeLayout(View home) {
            if (!isLaidOutAndVisible(home)) {
                return null;
            }
            View pages = home.findViewById(HOME_PAGES_ID);
            if (!(pages instanceof ViewGroup group) || group.getChildCount() == 0
                    || !isLaidOutAndVisible(pages)) {
                return null;
            }
            WindowInsets insets = decor.getRootWindowInsets();
            if (insets == null) {
                return null;
            }
            int topInset = insets.getInsets(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            View tabs = pages.findViewById(TOP_TABS_ID);
            NavigationBounds toolbar = readNavigationBounds(pages.findViewById(TOOLBAR_ID));
            NavigationBounds tabBar = readNavigationBounds(tabs);
            NavigationBounds navigation = tabs == null ? toolbar : tabBar;
            if (navigation == null || navigation.top() < topInset) {
                return null;
            }
            return new HomeLayout(home.getWidth(), home.getHeight(), topInset, toolbar, tabBar);
        }

        private NavigationBounds readNavigationBounds(View view) {
            if (!isLaidOutAndVisible(view) || view.getAlpha() <= 0f) {
                return null;
            }
            view.getLocationInWindow(navigationLocation);
            return new NavigationBounds(view, navigationLocation[0], navigationLocation[1] + view.getPaddingTop(),
                    view.getWidth(), view.getHeight());
        }

        private boolean isLaidOutAndVisible(View view) {
            return view != null && view.isShown() && view.isLaidOut()
                    && view.getWidth() > 0 && view.getHeight() > 0;
        }

        private void maskSplash() {
            if (splash == null || splash.getRootView() != decor) {
                View mainContent = decor.findViewById(MAIN_CONTENT_ID);
                View candidate = mainContent == null ? null : mainContent.findViewById(SPLASH_ID);
                if (!(candidate instanceof ViewGroup group)) {
                    splash = null;
                    return;
                }
                splash = group;
                maskedSplashes.add(group);
                group.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                log(Log.INFO, TAG, "Splash container registered for masking and touch bypass");
            }

            // Leave the app's own splash state intact so it can finish startup itself.
            splash.setTransitionAlpha(0f);
            if (!decor.isAttachedToWindow() || splash.isShown()) {
                hideVideoSurfaces(splash);
            }
        }

        private void hideVideoSurfaces(View view) {
            if (view instanceof SurfaceView surface) {
                // A SurfaceView can render in a separate compositor layer.
                surface.setAlpha(0f);
            } else if (view instanceof ViewGroup group) {
                for (int i = 0; i < group.getChildCount(); i++) {
                    hideVideoSurfaces(group.getChildAt(i));
                }
            }
        }

        private void removeCover() {
            if (coverVisible) {
                decor.getOverlay().remove(cover);
                coverVisible = false;
                coveredActivities.remove(activity);
            }
            handler.removeCallbacks(recheckHome);
            handler.removeCallbacks(skipReadySplash);
        }

        @Override
        public void onViewAttachedToWindow(View view) {
        }

        @Override
        public void onViewDetachedFromWindow(View view) {
            stop();
        }

        private void stop() {
            ViewTreeObserver observer = decor.getViewTreeObserver();
            if (observer.isAlive()) {
                observer.removeOnPreDrawListener(this);
            }
            decor.removeOnAttachStateChangeListener(this);
            removeCover();
            blockedGestures.remove(activity);
        }
    }
}
