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

/**
 * Minimal alarm bridge for ColorOS Clock.
 *
 * AlarmKlaxon.start is the point at which Clock starts the actual ring. The hook forwards that
 * occurrence over HP's provider. A random per-process token protects the return broadcast that
 * asks Clock to execute its own native dismiss or snooze transition.
 */
final class ClockAlarmHook {
    private static final String TAG = "HealthPanelClockHook";
    private static final String KLAXON = "com.oplus.alarmclock.alert.AlarmKlaxon";
    private static final String SERVICE = "com.oplus.alarmclock.alert.AlarmService";
    private static final String STATE_MANAGER =
            "com.oplus.alarmclock.alarmclock.AlarmStateManager";
    private static final String CLOCK_PACKAGE = "com.coloros.alarmclock";
    private static final int PROVIDER_RETRIES = 5;

    private ClockAlarmHook() {}

    static Runnable install(XposedInterface module, ClassLoader loader, String ownerPackage)
            throws ReflectiveOperationException {
        Class<?> klaxon = load(loader, KLAXON);
        Class<?> service = load(loader, SERVICE);
        Class<?> stateManager = load(loader, STATE_MANAGER);
        Method start = findKlaxonStart(klaxon);
        if (start == null) throw new NoSuchMethodException("Clock alarm start shape");
        Class<?> occurrence = start.getParameterTypes()[1];
        if (occurrence.isPrimitive() || occurrence.isArray() || occurrence.getClassLoader() != loader) {
            throw new NoSuchMethodException("Clock occurrence shape");
        }
        Method dismiss = stateMethod(stateManager, Context.class, occurrence, "p");
        Method snooze = stateMethod(stateManager, Context.class, occurrence, "t");
        Method destroy = service.getDeclaredMethod("onDestroy");
        int flags = destroy.getModifiers();
        if (destroy.getReturnType() != void.class || !Modifier.isPublic(flags) ||
                Modifier.isStatic(flags)) {
            throw new NoSuchMethodException("Clock service destroy shape");
        }

        Bridge bridge = new Bridge(ownerPackage, dismiss, snooze);
        List<XposedInterface.HookHandle> handles = new ArrayList<>();
        try {
            handles.add(hook(module, start, "hp.clock.alarm.start").intercept(chain -> {
                Object result = chain.proceed();
                try {
                    bridge.ring((Context) chain.getArg(0), chain.getArg(1));
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to forward alarm ring", error);
                }
                return result;
            }));
            handles.add(hook(module, destroy, "hp.clock.alarm.destroy").intercept(chain -> {
                Object result = chain.proceed();
                try {
                    bridge.close((Service) chain.getThisObject());
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to forward alarm close", error);
                }
                return result;
            }));
        } catch (Throwable failed) {
            for (XposedInterface.HookHandle handle : handles) {
                try { handle.unhook(); } catch (RuntimeException ignored) {}
            }
            throw failed;
        }
        Log.i(TAG, "Clock alarm bridge ready");
        return bridge::release;
    }

    private static XposedInterface.HookBuilder hook(
            XposedInterface module, Method method, String id) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        return builder;
    }

    private static Method findKlaxonStart(Class<?> klaxon) {
        Method match = null;
        for (Method method : klaxon.getDeclaredMethods()) {
            int flags = method.getModifiers();
            Class<?>[] args = method.getParameterTypes();
            if (!"start".equals(method.getName()) || method.getReturnType() != void.class ||
                    !Modifier.isPublic(flags) || !Modifier.isStatic(flags) ||
                    method.isSynthetic() || args.length != 3 || args[0] != Context.class ||
                    args[1].isPrimitive() || args[1].isArray() || args[2] != Boolean.class) {
                continue;
            }
            if (match != null) return null;
            match = method;
        }
        return match;
    }

    private static Method stateMethod(
            Class<?> stateManager, Class<?> context, Class<?> occurrence, String name)
            throws ReflectiveOperationException {
        Method method = stateManager.getDeclaredMethod(name, context, occurrence);
        int flags = method.getModifiers();
        if (method.getReturnType() != void.class || !Modifier.isPublic(flags) ||
                !Modifier.isStatic(flags)) {
            throw new NoSuchMethodException("Clock state transition shape");
        }
        return method;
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
        final Object occurrence;
        final Service service;

        Ring(String key, long posted, Context context, Object occurrence, Service service) {
            this.key = key;
            this.posted = posted;
            this.context = context;
            this.occurrence = occurrence;
            this.service = service;
        }
    }

    private static final class Bridge {
        private final String ownerPackage;
        private final Method dismiss;
        private final Method snooze;
        private final String token;
        private final Handler main = new Handler(Looper.getMainLooper());
        private BroadcastReceiver receiver;
        private Context receiverApp;
        private volatile Ring active;
        private volatile Service service;

        Bridge(String ownerPackage, Method dismiss, Method snooze) {
            this.ownerPackage = ownerPackage;
            this.dismiss = dismiss;
            this.snooze = snooze;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.encodeToString(
                    random, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        }

        synchronized void ring(Context context, Object occurrence) {
            if (context == null || occurrence == null) return;
            Context app = context.getApplicationContext();
            ensureReceiver(app);
            long now = System.currentTimeMillis();
            Ring previous = active;
            if (previous != null && previous.occurrence == occurrence &&
                    now - previous.posted < 5_000L) {
                return;
            }
            String key = "hp-clock-alarm:" + Long.toHexString(now) + ":" +
                    Integer.toHexString(System.identityHashCode(occurrence));
            Ring next = new Ring(key, now, app, occurrence, service);
            active = next;
            Bundle request = new Bundle();
            request.putString(WatchReminderBridgeContract.EXTRA_TOKEN, token);
            request.putString(WatchReminderBridgeContract.EXTRA_KEY, key);
            request.putString(
                    WatchReminderBridgeContract.EXTRA_KIND,
                    WatchReminderBridgeContract.KIND_ALARM);
            request.putLong(WatchReminderBridgeContract.EXTRA_POSTED, now);
            request.putString(
                    WatchReminderBridgeContract.EXTRA_TITLE,
                    ClockAlarmText.title(occurrence));
            request.putInt(
                    WatchReminderBridgeContract.EXTRA_SNOOZE_MINUTES,
                    ClockAlarmText.snoozeMinutes(occurrence));
            forward(next, request, 0);
        }

        private void forward(Ring ring, Bundle request, int attempt) {
            Context context = ring.context;
            try {
                Bundle response = context.getContentResolver().call(
                        Uri.parse("content://" + ownerPackage + ".reminder"),
                        WatchReminderBridgeContract.METHOD_RING,
                        null,
                        request);
                boolean accepted = response != null && response.getBoolean("accepted", false);
                Log.i(TAG, accepted ? "Alarm ring forwarded" : "Alarm ring not accepted");
                if (!accepted && active == ring) active = null;
            } catch (RuntimeException unavailable) {
                if (active != ring) return;
                if (attempt < PROVIDER_RETRIES) {
                    long delay = 350L * (attempt + 1);
                    Log.w(TAG, "Retrying HP reminder provider in " + delay + " ms");
                    main.postDelayed(() -> {
                        if (active == ring) forward(ring, request, attempt + 1);
                    }, delay);
                } else {
                    active = null;
                    Log.w(TAG, "HP reminder provider unavailable", unavailable);
                }
            }
        }

        synchronized void close(Service destroyed) {
            if (destroyed != null && service == null) service = destroyed;
            Ring current = active;
            if (current == null) return;
            if (destroyed != null && current.service != null && current.service != destroyed) return;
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
                Log.w(TAG, "HP reminder provider unavailable while closing", unavailable);
            }
        }

        synchronized void release() {
            close(null);
            main.removeCallbacksAndMessages(null);
            BroadcastReceiver currentReceiver = receiver;
            Context context = receiverApp;
            receiver = null;
            receiverApp = null;
            service = null;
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
            if (!token.equals(supplied) || !current.key.equals(key)) return;
            try {
                if (WatchReminderBridgeContract.OPERATION_DISMISS.equals(operation)) {
                    dismiss.invoke(null, current.context, current.occurrence);
                } else if (WatchReminderBridgeContract.OPERATION_SNOOZE.equals(operation)) {
                    snooze.invoke(null, current.context, current.occurrence);
                } else {
                    return;
                }
                Log.i(TAG, "Watch action applied: " + operation);
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w(TAG, "Watch action failed", error);
            }
        }

    }
}
