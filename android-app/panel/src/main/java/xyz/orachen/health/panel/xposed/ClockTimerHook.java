package xyz.orachen.health.panel.xposed;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** Bridges ColorOS countdown completion to HP and routes watch Stop/Repeat to Clock. */
final class ClockTimerHook {
    private static final String TAG = "HealthPanelTimerHook";
    private static final String VIEW = "com.oplus.alarmclock.timer.TimerFloatingViewService";
    private static final String KLAXON = "com.oplus.alarmclock.timer.TimerKlaxon";
    private static final String CLOCK_PACKAGE = "com.coloros.alarmclock";
    private static final String START = "start_timer_action";
    private static final String INDEX = "timer_index";
    private static final String FIRST_START = "timer_first_start_time";
    private static final String NAME = "timer_name";
    private static final int PROVIDER_RETRIES = 5;

    private ClockTimerHook() {}

    static Runnable install(XposedInterface module, ClassLoader loader, String ownerPackage)
            throws ReflectiveOperationException {
        Class<?> view = load(loader, VIEW);
        Class<?> klaxon = load(loader, KLAXON);
        Method show = findShow(view);
        if (show == null) throw new NoSuchMethodException("Clock timer display shape");
        Method stop = view.getDeclaredMethod("e", Context.class, boolean.class);
        int stopFlags = stop.getModifiers();
        if (stop.getReturnType() != void.class || !Modifier.isPublic(stopFlags) ||
                !Modifier.isStatic(stopFlags)) {
            throw new NoSuchMethodException("Clock timer stop shape");
        }
        Method destroy = klaxon.getDeclaredMethod("onDestroy");
        int destroyFlags = destroy.getModifiers();
        if (destroy.getReturnType() != void.class || !Modifier.isPublic(destroyFlags) ||
                Modifier.isStatic(destroyFlags)) {
            throw new NoSuchMethodException("Clock timer sound destroy shape");
        }

        Bridge bridge = new Bridge(ownerPackage, stop);
        List<XposedInterface.HookHandle> handles = new ArrayList<>();
        try {
            handles.add(hook(module, show, "hp.clock.timer.show").intercept(chain -> {
                Object result = chain.proceed();
                try {
                    bridge.shown(
                            (Context) chain.getArg(0),
                            (Intent) chain.getArg(1),
                            (String) chain.getArg(3));
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to forward countdown alert", error);
                }
                return result;
            }));
            handles.add(hook(module, destroy, "hp.clock.timer.destroy").intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Service sound = (Service) chain.getThisObject();
                    bridge.closed(sound.getApplicationContext(), sound);
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to forward countdown close", error);
                }
                return result;
            }));
        } catch (Throwable failed) {
            for (XposedInterface.HookHandle handle : handles) {
                try { handle.unhook(); } catch (RuntimeException ignored) {}
            }
            throw failed;
        }
        Log.i(TAG, "Clock timer bridge ready");
        return bridge::release;
    }

    private static XposedInterface.HookBuilder hook(
            XposedInterface module, Method method, String id) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        return builder;
    }

    private static Method findShow(Class<?> view) {
        Method match = null;
        for (Method method : view.getDeclaredMethods()) {
            int flags = method.getModifiers();
            Class<?>[] args = method.getParameterTypes();
            if (method.getReturnType() != void.class || !Modifier.isPublic(flags) ||
                    Modifier.isStatic(flags) || method.isSynthetic() || args.length != 4 ||
                    args[0] != view || args[1] != Intent.class ||
                    args[2] != String.class || args[3] != String.class) {
                continue;
            }
            if (match != null) return null;
            match = method;
        }
        return match;
    }

    private static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException(name);
        return type;
    }

    private static final class Ring {
        final String key;
        final long posted;
        final Context context;

        Ring(String key, long posted, Context context) {
            this.key = key;
            this.posted = posted;
            this.context = context;
        }
    }

    private static final class Bridge {
        private final String ownerPackage;
        private final Method stop;
        private final String token;
        private final Handler main = new Handler(Looper.getMainLooper());
        private BroadcastReceiver receiver;
        private Context receiverApp;
        private volatile Ring active;

        Bridge(String ownerPackage, Method stop) {
            this.ownerPackage = ownerPackage;
            this.stop = stop;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.encodeToString(
                    random, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        }

        synchronized void shown(Context context, Intent intent, String displayedIndex) {
            if (context == null || intent == null || !START.equals(intent.getAction())) return;
            String rawIndex = intent.getStringExtra(INDEX);
            if (rawIndex == null || !rawIndex.equals(displayedIndex)) return;
            long id;
            long firstStart;
            try {
                id = Long.parseLong(rawIndex);
                firstStart = intent.getLongExtra(FIRST_START, -1L);
            } catch (NumberFormatException ignored) {
                return;
            }
            if (id <= 0 || firstStart <= 0) return;
            Context app = context.getApplicationContext();
            ensureReceiver(app);
            String key = "hp-clock-timer:" + id + ":" + firstStart;
            Ring previous = active;
            if (previous != null && key.equals(previous.key)) return;
            long now = System.currentTimeMillis();
            Ring next = new Ring(key, now, app);
            active = next;
            Bundle request = new Bundle();
            request.putString(WatchReminderBridgeContract.EXTRA_TOKEN, token);
            request.putString(WatchReminderBridgeContract.EXTRA_KEY, key);
            request.putString(
                    WatchReminderBridgeContract.EXTRA_KIND,
                    WatchReminderBridgeContract.KIND_TIMER);
            request.putLong(WatchReminderBridgeContract.EXTRA_POSTED, now);
            request.putString(
                    WatchReminderBridgeContract.EXTRA_TITLE,
                    ClockAlarmText.safeLabel(intent.getStringExtra(NAME), "倒计时"));
            request.putInt(WatchReminderBridgeContract.EXTRA_SNOOZE_MINUTES, 5);
            forward(next, request, 0);
        }

        private void forward(Ring ring, Bundle request, int attempt) {
            try {
                Bundle response = ring.context.getContentResolver().call(
                        Uri.parse("content://" + ownerPackage + ".reminder"),
                        WatchReminderBridgeContract.METHOD_RING,
                        null,
                        request);
                boolean accepted = response != null && response.getBoolean("accepted", false);
                Log.i(TAG, accepted ? "Timer alert forwarded" : "Timer alert not accepted");
                if (!accepted && active == ring) active = null;
            } catch (RuntimeException unavailable) {
                if (active != ring) return;
                if (attempt < PROVIDER_RETRIES) {
                    long delay = 350L * (attempt + 1);
                    Log.w(TAG, "Retrying HP timer provider in " + delay + " ms");
                    main.postDelayed(() -> {
                        if (active == ring) forward(ring, request, attempt + 1);
                    }, delay);
                } else {
                    active = null;
                    Log.w(TAG, "HP timer provider unavailable", unavailable);
                }
            }
        }

        synchronized void closed(Context context, Service sound) {
            Ring current = active;
            if (current == null) return;
            active = null;
            Bundle request = new Bundle();
            request.putString(WatchReminderBridgeContract.EXTRA_TOKEN, token);
            request.putString(WatchReminderBridgeContract.EXTRA_KEY, current.key);
            request.putLong(WatchReminderBridgeContract.EXTRA_POSTED, current.posted);
            try {
                current.context.getContentResolver().call(
                        Uri.parse("content://" + ownerPackage + ".reminder"),
                        WatchReminderBridgeContract.METHOD_CLOSE,
                        null,
                        request);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "HP timer provider unavailable while closing", unavailable);
            }
        }

        synchronized void release() {
            closed(null, null);
            main.removeCallbacksAndMessages(null);
            BroadcastReceiver currentReceiver = receiver;
            Context context = receiverApp;
            receiver = null;
            receiverApp = null;
            if (currentReceiver != null && context != null) {
                try {
                    context.unregisterReceiver(currentReceiver);
                } catch (RuntimeException ignored) {}
            }
        }

        private synchronized void ensureReceiver(Context app) {
            if (receiver != null) return;
            receiverApp = app;
            receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    onAction(intent);
                }
            };
            IntentFilter filter = new IntentFilter(
                    WatchReminderBridgeContract.action(ownerPackage));
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
        }

        private void onAction(Intent intent) {
            Ring current = active;
            if (current == null || intent == null ||
                    !CLOCK_PACKAGE.equals(intent.getPackage())) return;
            String supplied = intent.getStringExtra(WatchReminderBridgeContract.EXTRA_TOKEN);
            String key = intent.getStringExtra(WatchReminderBridgeContract.EXTRA_KEY);
            String operation = intent.getStringExtra(
                    WatchReminderBridgeContract.EXTRA_OPERATION);
            if (!token.equals(supplied) || !current.key.equals(key) ||
                    !(WatchReminderBridgeContract.OPERATION_DISMISS.equals(operation) ||
                        WatchReminderBridgeContract.OPERATION_SNOOZE.equals(operation))) {
                return;
            }
            // The watch may keep the repeat timer locally after Clock's alert is stopped.
            main.post(() -> {
                if (active != current) return;
                try {
                    stop.invoke(null, current.context, false);
                    Log.i(TAG, "Watch action applied: " + operation);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    Log.w(TAG, "Watch timer action failed", error);
                }
            });
        }
    }
}
