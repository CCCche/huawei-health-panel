package xyz.orachen.health.panel.xposed;

import android.app.Activity;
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
import android.util.LongSparseArray;
import io.github.libxposed.api.XposedInterface;
import java.io.Serializable;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * Bridges ColorOS Calendar's native ForceAlert surface to HP.
 *
 * <p>Calendar 17.9.x publishes no ringing callback or useful ringing notification. Its strong
 * reminder is started inline by {@code ForceAlertService.onStartCommand}, and the same live UI
 * exposes native dismiss and snooze methods. This adapter validates that exact obfuscated shape
 * before hooking and fails closed for other Calendar versions, leaving HP's notification fallback
 * available.
 */
final class CalendarForceAlertHook {
    private static final String TAG = "HealthPanelCalendarHook";
    private static final String CALENDAR_PACKAGE = "com.coloros.calendar";
    private static final String SERVICE =
            "com.android.calendar.alerts.ForceAlertService";
    private static final String INFO =
            "com.android.calendar.alerts.INotificationInfo";
    private static final String TODO_INFO =
            "com.android.calendar.alerts.TaskNotificationInfo";
    private static final String LOCK_SCREEN =
            "com.coloros.calendar.business.forcealertbiz.component.ForceAlertLockScreen";
    private static final String FLUID_MANAGER =
            "com.android.calendar.seedling.notificationfluidcard.FluidSeedingManager";
    private static final String FLUID_RINGTONE =
            "com.android.calendar.seedling.notificationfluidcard.RingtoneAndVibrateManager";
    private static final String FLUID_CARD_PACKAGE =
            "com.android.calendar.seedling.notificationfluidcard.card.";
    private static final int PROVIDER_RETRIES = 5;

    private CalendarForceAlertHook() {}

    static Runnable install(XposedInterface module, ClassLoader loader, String ownerPackage)
            throws ReflectiveOperationException {
        Contract contract = new Contract(loader);
        Bridge bridge = new Bridge(ownerPackage, contract);
        List<XposedInterface.HookHandle> handles = new ArrayList<>();
        try {
            handles.add(hook(module, contract.startCommand, "hp.calendar.force.start")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            bridge.shown(
                                    (Service) chain.getThisObject(),
                                    (Intent) chain.getArg(0));
                        } catch (Throwable error) {
                            Log.w(TAG, "Unable to forward calendar reminder", error);
                        }
                        return result;
                    }));
            handles.add(hook(module, contract.stopRing, "hp.calendar.force.stop")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (Boolean.FALSE.equals(chain.getArg(0))) bridge.stopped();
                        } catch (Throwable error) {
                            Log.w(TAG, "Unable to forward calendar close", error);
                        }
                        return result;
                    }));
            handles.add(hook(module, contract.lockCreate, "hp.calendar.lock.create")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        bridge.lockCreated((Activity) chain.getThisObject());
                        return result;
                    }));
            handles.add(hook(module, contract.lockDestroy, "hp.calendar.lock.destroy")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        bridge.lockDestroyed((Activity) chain.getThisObject());
                        return result;
                    }));
        } catch (Throwable failed) {
            for (XposedInterface.HookHandle handle : handles) {
                try {
                    handle.unhook();
                } catch (RuntimeException ignored) {}
            }
            throw failed;
        }
        Log.i(TAG, "Calendar force-alert bridge ready fluid=" +
                contract.hasFluidCards() +
                " delegate=" + (contract.fluidDelegate != null));
        return bridge::release;
    }

    private static XposedInterface.HookBuilder hook(
            XposedInterface module, Method method, String id) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        return builder;
    }

    private static Class<?> load(ClassLoader loader, String name)
            throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException(name);
        return type;
    }

    private static Field field(
            Class<?> owner,
            String name,
            Class<?> expectedType,
            boolean expectedStatic)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if ((field.getType() != expectedType && !expectedType.isAssignableFrom(field.getType())) ||
                Modifier.isStatic(field.getModifiers()) != expectedStatic) {
            throw new NoSuchFieldException("Calendar field shape: " + name);
        }
        field.setAccessible(true);
        return field;
    }

    private static Method method(
            Class<?> owner,
            String name,
            Class<?> returnType,
            boolean expectedStatic,
            Class<?>... parameters)
            throws ReflectiveOperationException {
        Method method;
        try {
            method = owner.getDeclaredMethod(name, parameters);
        } catch (NoSuchMethodException delegated) {
            method = owner.getMethod(name, parameters);
        }
        int flags = method.getModifiers();
        if (method.getReturnType() != returnType ||
                Modifier.isStatic(flags) != expectedStatic) {
            throw new NoSuchMethodException("Calendar method shape: " + name);
        }
        method.setAccessible(true);
        return method;
    }

    private static final class Contract {
        final Class<?> infoType;
        final Class<?> todoInfoType;
        final Class<?> beanType;
        final Class<?> listenerType;
        final Class<?> fluidsProxyType;
        final Class<?> fluidForceCardType;

        final Method startCommand;
        final Method stopRing;
        final Field showing;
        final Field records;
        final Field recordInfo;
        final Method isForceAlert;
        final Method title;
        final Method targetId;
        final Method alarmTime;

        final Class<?> lockType;
        final Method lockCreate;
        final Method lockDestroy;
        final Method lockDismiss;
        final Method lockSnooze;

        final Class<?> topType;
        final Field topInstance;
        final Field topShowing;
        final Method topDismiss;
        final Method topSnooze;

        final Class<?> fluidManagerType;
        final Field fluidManagerInstance;
        final Method fluidGetForceCards;
        final Field fluidRingtoneInstance;
        final Method fluidStopRingtone;
        final Field fluidDelegate;
        private volatile Object fluidManager;
        private volatile Object fluidRingtone;

        Contract(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> service = load(loader, SERVICE);
            Class<?> controller = load(loader, "vu2");
            Class<?> record = load(loader, "pu2");
            infoType = load(loader, INFO);
            todoInfoType = loadOptional(loader, TODO_INFO);
            beanType = load(loader, "ju2");
            listenerType = load(loader, "ku2");

            startCommand = method(
                    service, "onStartCommand", int.class, false,
                    Intent.class, int.class, int.class);
            stopRing = method(controller, "f", void.class, true, boolean.class);
            showing = field(controller, "b", boolean.class, true);
            records = field(service, "f", LongSparseArray.class, true);
            recordInfo = field(record, "b", infoType, false);
            isForceAlert = method(infoType, "isForceAlert", boolean.class, false);
            title = method(infoType, "getTitle", String.class, false);
            targetId = method(infoType, "getTargetId", long.class, false);
            alarmTime = method(infoType, "getAlarmTime", long.class, false);

            lockType = load(loader, LOCK_SCREEN);
            lockCreate = method(lockType, "onCreate", void.class, false, Bundle.class);
            lockDestroy = method(lockType, "onDestroy", void.class, false);
            lockDismiss = method(lockType, "k", void.class, false);
            lockSnooze = method(lockType, "f", void.class, false);

            topType = load(loader, "pm6");
            topInstance = topType.getDeclaredField("u");
            topShowing = field(topType, "v", boolean.class, true);
            if (!Modifier.isStatic(topInstance.getModifiers()) ||
                    topInstance.getType().isPrimitive()) {
                throw new NoSuchFieldException("Calendar top window instance");
            }
            topInstance.setAccessible(true);
            topDismiss = method(topType, "i", void.class, false);
            topSnooze = method(topType, "a", void.class, false);

            Class<?> proxy = null;
            Class<?> forceCard = null;
            Field delegate = null;
            try {
                proxy = load(loader, FLUID_CARD_PACKAGE + "FluidSeedingCardProxy");
                forceCard = load(loader, FLUID_CARD_PACKAGE + "ForceReminderCard");
                Class<?> cardContract =
                        load(loader, FLUID_CARD_PACKAGE + "IFluidSeedingCard");
                Field candidate = proxy.getDeclaredField("$$delegate_0");
                if (candidate.getType() == cardContract &&
                        Modifier.isFinal(candidate.getModifiers()) &&
                        !Modifier.isStatic(candidate.getModifiers()) &&
                        cardContract.isAssignableFrom(forceCard)) {
                    candidate.setAccessible(true);
                    delegate = candidate;
                }
            } catch (ReflectiveOperationException | LinkageError failure) {
                Log.w(TAG, "Calendar fluid card shape unavailable", failure);
            }

            Class<?> managerType = null;
            Field managerInstance = null;
            Method getCards = null;
            try {
                managerType = load(loader, FLUID_MANAGER);
                managerInstance = managerType.getDeclaredField("INSTANCE");
                managerInstance.setAccessible(true);
                getCards = managerType.getMethod("getForceAlertFluidSeedingCards");
            } catch (ReflectiveOperationException | LinkageError failure) {
                Log.w(TAG, "Calendar fluid manager shape unavailable", failure);
                managerType = null;
                managerInstance = null;
                getCards = null;
            }

            Class<?> ringtoneType = null;
            Field ringtoneInstance = null;
            Method stopRingtone = null;
            try {
                ringtoneType = load(loader, FLUID_RINGTONE);
                ringtoneInstance = ringtoneType.getDeclaredField("INSTANCE");
                ringtoneInstance.setAccessible(true);
                stopRingtone = ringtoneType.getMethod("stopRingtoneAndVibrate");
            } catch (ReflectiveOperationException | LinkageError failure) {
                Log.w(TAG, "Calendar fluid ringtone shape unavailable", failure);
                ringtoneType = null;
                ringtoneInstance = null;
                stopRingtone = null;
            }
            fluidsProxyType = proxy;
            fluidForceCardType = forceCard;
            fluidDelegate = delegate;
            fluidManagerType = managerType;
            fluidManagerInstance = managerInstance;
            fluidGetForceCards = getCards;
            fluidRingtoneInstance = ringtoneInstance;
            fluidStopRingtone = stopRingtone;
        }

        boolean hasFluidCards() {
            return fluidManagerType != null && fluidManagerInstance != null &&
                    fluidGetForceCards != null;
        }

        boolean current(Object info) throws ReflectiveOperationException {
            if (info == null || !showing.getBoolean(null)) return false;
            Object raw = records.get(null);
            if (!(raw instanceof LongSparseArray<?>)) return false;
            LongSparseArray<?> posted = (LongSparseArray<?>) raw;
            if (posted.size() != 1) return false;
            Object record = posted.valueAt(0);
            return recordInfo.getDeclaringClass().isInstance(record) &&
                    recordInfo.get(record) == info &&
                    Boolean.TRUE.equals(isForceAlert.invoke(info));
        }

        Occurrence occurrence(Object info) {
            if (info == null) return null;
            try {
                long id = (Long) targetId.invoke(info);
                long at = (Long) alarmTime.invoke(info);
                return id > 0L && at > 0L ? new Occurrence(info.getClass(), id, at) : null;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }

        String safeTitle(Object info) {
            try {
                Object raw = title.invoke(info);
                if (raw instanceof String) {
                    String fallback = todoInfoType != null && todoInfoType.isInstance(info)
                            ? "待办提醒" : "日程提醒";
                    return ClockAlarmText.safeLabel((String) raw, fallback);
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
            return "日程提醒";
        }

        Object boundInfo(Object ui) {
            return ui == null ? null : boundInfo(ui.getClass(), ui);
        }

        Object boundInfo(Class<?> owner, Object ui) {
            Field listener = null;
            Field bean = null;
            boolean wantStatic = ui == null;
            for (Class<?> type = owner;
                    type != null && type.getClassLoader() == owner.getClassLoader();
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) != wantStatic) continue;
                    if (listenerType.isAssignableFrom(field.getType())) {
                        if (listener != null) return null;
                        listener = field;
                    } else if (field.getType() == beanType) {
                        if (bean != null) return null;
                        bean = field;
                    }
                }
            }
            if (listener == null || bean == null) return null;
            try {
                listener.setAccessible(true);
                bean.setAccessible(true);
                Object data = bean.get(ui);
                Object callback = listener.get(ui);
                return data == null || callback == null
                        ? null : listenerInfo(callback, owner.getClassLoader());
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }

        Object lockInfo() {
            return boundInfo(lockType, null);
        }

        Object topInfo() {
            try {
                Object top = topInstance.get(null);
                return top != null && topShowing.getBoolean(null)
                        ? boundInfo(top) : null;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }

        private Object listenerInfo(Object listener, ClassLoader expectedLoader) {
            for (Class<?> type = listener.getClass();
                    type != null && type.getClassLoader() == expectedLoader;
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    String name = field.getType().getName();
                    if (!INFO.equals(name) && !TODO_INFO.equals(name)) continue;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(listener);
                        if (value != null) return value;
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                }
            }
            return null;
        }

        List<?> activeFluidCards() {
            if (!hasFluidCards()) return null;
            try {
                Object value = fluidGetForceCards.invoke(fluidManager());
                return value instanceof List<?>
                        ? new ArrayList<>((List<?>) value) : null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                return null;
            }
        }

        Occurrence cardOccurrence(Object card) {
            if (card == null || fluidsProxyType == null || !hasFluidCards()) return null;
            try {
                Object manager = fluidManager();
                Object actual = card;
                if (card.getClass() == fluidsProxyType) {
                    if (fluidDelegate == null) return null;
                    actual = fluidDelegate.get(card);
                    if (actual == null || actual.getClass() != fluidForceCardType) return null;
                }
                Object seed = actual.getClass().getMethod("getNowCard").invoke(actual);
                if (seed == null) return null;
                String id = (String) seed.getClass()
                        .getMethod("getServiceInstanceId").invoke(seed);
                if (id == null || id.isEmpty()) return null;
                Object model = manager.getClass()
                        .getMethod("getFluidSeedingModel", String.class)
                        .invoke(manager, id);
                if (model == null) return null;
                Object info = model.getClass().getMethod("toNotificationInfo").invoke(model);
                Occurrence result = occurrence(info);
                Log.i(TAG, "Calendar card match info=" +
                        (info == null ? "null" : info.getClass().getName()) +
                        " occurrence=" + result);
                return result;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                Log.w(TAG, "Calendar card occurrence unavailable", failure);
                return null;
            }
        }

        void stopFluidRingtone() {
            if (fluidRingtoneInstance == null || fluidStopRingtone == null) return;
            try {
                fluidStopRingtone.invoke(fluidRingtone());
            } catch (ReflectiveOperationException | RuntimeException |
                    LinkageError ignored) {}
        }

        private Object fluidManager() throws ReflectiveOperationException {
            Object value = fluidManager;
            if (value != null) return value;
            synchronized (this) {
                value = fluidManager;
                if (value == null) {
                    value = fluidManagerInstance.get(null);
                    fluidManager = value;
                }
                return value;
            }
        }

        private Object fluidRingtone() throws ReflectiveOperationException {
            Object value = fluidRingtone;
            if (value != null) return value;
            synchronized (this) {
                value = fluidRingtone;
                if (value == null) {
                    value = fluidRingtoneInstance.get(null);
                    fluidRingtone = value;
                }
                return value;
            }
        }

        private static Class<?> loadOptional(ClassLoader loader, String name) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError ignored) {
                return null;
            }
        }
    }

    private static final class Occurrence {
        final Class<?> type;
        final long id;
        final long time;

        Occurrence(Class<?> type, long id, long time) {
            this.type = type;
            this.id = id;
            this.time = time;
        }

        boolean same(Occurrence other) {
            return other != null && type == other.type &&
                    id == other.id && time == other.time;
        }

        @Override
        public String toString() {
            return type.getName() + "#" + id + "@" + time;
        }
    }

    private static final class Target {
        final String key;
        final long posted;
        final Object info;
        final Occurrence occurrence;

        Target(
                String key,
                long posted,
                Object info,
                Occurrence occurrence) {
            this.key = key;
            this.posted = posted;
            this.info = info;
            this.occurrence = occurrence;
        }
    }

    private static final class Bridge {
        private final String ownerPackage;
        private final Contract contract;
        private final String token;
        private final Handler main = new Handler(Looper.getMainLooper());
        private volatile Target active;
        private volatile WeakReference<Activity> activeLock =
                new WeakReference<>(null);
        private BroadcastReceiver receiver;
        private Context receiverApp;

        Bridge(String ownerPackage, Contract contract) {
            this.ownerPackage = ownerPackage;
            this.contract = contract;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.encodeToString(
                    random, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        }

        void lockCreated(Activity activity) {
            if (activity != null) activeLock = new WeakReference<>(activity);
        }

        void lockDestroyed(Activity activity) {
            if (activity != null && activeLock.get() == activity) {
                activeLock = new WeakReference<>(null);
            }
        }

        synchronized void shown(Service service, Intent intent) {
            if (service == null || intent == null) return;
            Object info = logInfo(intent);
            try {
                if (!contract.current(info)) return;
                long now = System.currentTimeMillis();
                Target previous = active;
                if (previous != null) {
                    if (previous.info == info && now - previous.posted < 5_000L) return;
                    active = null;
                    closeProvider(previous, "superseded");
                }
                Context app = service.getApplicationContext();
                ensureReceiver(app);

                Occurrence occurrence = contract.occurrence(info);
                long id = occurrence == null ? 0L : occurrence.id;
                String kind = contract.todoInfoType != null &&
                        contract.todoInfoType.isInstance(info) ? "todo" : "event";
                String identity = id > 0L
                        ? Long.toString(id)
                        : Integer.toHexString(System.identityHashCode(info));
                String key = "hp-calendar:" + kind + ":" + identity + "@" +
                        (now / 5_000L);
                Target next = new Target(key, now, info, occurrence);
                active = next;

                Bundle request = new Bundle();
                request.putString(WatchReminderBridgeContract.EXTRA_TOKEN, token);
                request.putString(WatchReminderBridgeContract.EXTRA_KEY, key);
                request.putString(
                        WatchReminderBridgeContract.EXTRA_KIND,
                        WatchReminderBridgeContract.KIND_CALENDAR);
                request.putLong(WatchReminderBridgeContract.EXTRA_POSTED, now);
                request.putString(
                        WatchReminderBridgeContract.EXTRA_TITLE,
                        contract.safeTitle(info));
                request.putInt(
                        WatchReminderBridgeContract.EXTRA_SNOOZE_MINUTES,
                        5);
                forward(app, next, request, 0);
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w(TAG, "Unable to inspect calendar force alert", error);
            }
        }

        private Object topObject() {
            try {
                return contract.topInstance.get(null);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }

        private void forward(Context app, Target target, Bundle request, int attempt) {
            try {
                Bundle response = app.getContentResolver().call(
                        Uri.parse("content://" + ownerPackage + ".reminder"),
                        WatchReminderBridgeContract.METHOD_RING,
                        null,
                        request);
                boolean accepted = response != null &&
                        response.getBoolean("accepted", false);
                Log.i(TAG, accepted
                        ? "Calendar reminder forwarded"
                        : "Calendar reminder not accepted");
                if (!accepted && active == target) active = null;
            } catch (RuntimeException unavailable) {
                if (active != target) return;
                if (attempt < PROVIDER_RETRIES) {
                    long delay = 350L * (attempt + 1);
                    Log.w(TAG, "Retrying HP reminder provider in " + delay + " ms");
                    main.postDelayed(() -> {
                        if (active == target) {
                            forward(app, target, request, attempt + 1);
                        }
                    }, delay);
                } else {
                    active = null;
                    Log.w(TAG, "HP reminder provider unavailable", unavailable);
                }
            }
        }

        synchronized void stopped() {
            Target current = active;
            if (current == null) return;
            active = null;
            closeProvider(current, "native-stop");
        }

        synchronized void release() {
            stopped();
            main.removeCallbacksAndMessages(null);
            activeLock = new WeakReference<>(null);
            BroadcastReceiver currentReceiver = receiver;
            Context context = receiverApp;
            receiver = null;
            receiverApp = null;
            if (currentReceiver != null && context != null) {
                try {
                    context.unregisterReceiver(currentReceiver);
                } catch (RuntimeException ignored) {}
            }
            WatchDiagnosticsContextHolder.clear();
        }

        private void closeProvider(Target target, String reason) {
            Context app = WatchDiagnosticsContextHolder.application();
            if (app == null) return;
            Bundle request = new Bundle();
            request.putString(WatchReminderBridgeContract.EXTRA_TOKEN, token);
            request.putString(WatchReminderBridgeContract.EXTRA_KEY, target.key);
            request.putLong(WatchReminderBridgeContract.EXTRA_POSTED, target.posted);
            try {
                app.getContentResolver().call(
                        Uri.parse("content://" + ownerPackage + ".reminder"),
                        WatchReminderBridgeContract.METHOD_CLOSE,
                        null,
                        request);
                Log.i(TAG, "Calendar reminder closed: " + reason);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "HP reminder provider unavailable while closing", unavailable);
            }
        }

        private synchronized void ensureReceiver(Context app) {
            if (receiver != null) return;
            WatchDiagnosticsContextHolder.set(app);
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
            Target current = active;
            if (current == null || intent == null ||
                    !CALENDAR_PACKAGE.equals(intent.getPackage())) return;
            String supplied =
                    intent.getStringExtra(WatchReminderBridgeContract.EXTRA_TOKEN);
            String key = intent.getStringExtra(WatchReminderBridgeContract.EXTRA_KEY);
            String operation = intent.getStringExtra(
                    WatchReminderBridgeContract.EXTRA_OPERATION);
            if (!token.equals(supplied) || !current.key.equals(key) ||
                    !(WatchReminderBridgeContract.OPERATION_DISMISS.equals(operation) ||
                        WatchReminderBridgeContract.OPERATION_SNOOZE.equals(operation))) {
                return;
            }
            main.post(() -> applyAction(current, operation));
        }

        private void applyAction(Target target, String operation) {
            if (active != target) return;
            try {
                if (!contract.current(target.info)) return;
                boolean snooze =
                        WatchReminderBridgeContract.OPERATION_SNOOZE.equals(operation);
                String mode = dispatch(target, snooze);
                Log.i(TAG, mode == null
                        ? "Calendar watch action unavailable: " + operation
                        : "Watch action applied: " + operation + " via " + mode);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                Log.w(TAG, "Calendar watch action failed", error);
            }
        }

        private String dispatch(Target target, boolean snooze)
                throws ReflectiveOperationException {
            List<?> cards = contract.activeFluidCards();
            Object card = matchingCard(cards, target.occurrence);
            Log.i(TAG, "Calendar action cards=" +
                    (cards == null ? "null" : cards.size()) +
                    " target=" + target.occurrence +
                    " match=" + (card == null ? "null" : card.getClass().getName()));
            if (cards != null && !cards.isEmpty() && card == null) return null;
            if (card != null && active == target && contract.current(target.info)) {
                if (snooze) {
                    invokeNoArg(card, "laterReminder");
                    if (active != target || !contract.current(target.info) ||
                            matchingCard(contract.activeFluidCards(), target.occurrence) != card) {
                        return null;
                    }
                    return "FLUID_CARD";
                }
                invokeNoArg(card, "closeFluidCard");
                List<?> remaining = contract.activeFluidCards();
                if (active == target && contract.current(target.info) &&
                        remaining != null &&
                        remaining.stream().allMatch(other -> other == card)) {
                    contract.stopFluidRingtone();
                }
                return "FLUID_CARD";
            }
            if (cards != null && !cards.isEmpty()) return null;

            Activity lock = activeLock.get();
            if (lock != null &&
                    !lock.isFinishing() && !lock.isDestroyed() &&
                    active == target && contract.current(target.info) &&
                    contract.lockInfo() == target.info) {
                (snooze ? contract.lockSnooze : contract.lockDismiss).invoke(lock);
                return "LOCK_SCREEN";
            }
            Object currentTop = topObject();
            if (currentTop != null &&
                    active == target && contract.current(target.info) &&
                    contract.topInfo() == target.info) {
                (snooze ? contract.topSnooze : contract.topDismiss).invoke(currentTop);
                return "TOP_WINDOW";
            }
            Log.i(TAG, "Calendar live UI unavailable lock=" +
                    (lock != null ? "present" : "null") +
                    " top=" + (currentTop != null ? "present" : "null") +
                    " topInfo=" + contract.topInfo());
            return null;
        }

        private Object matchingCard(List<?> cards, Occurrence expected) {
            if (cards == null || expected == null) return null;
            Object match = null;
            for (Object card : cards) {
                Occurrence actual = contract.cardOccurrence(card);
                if (!expected.same(actual)) continue;
                if (match != null) return null;
                match = card;
            }
            return match;
        }

        private static void invokeNoArg(Object owner, String name)
                throws ReflectiveOperationException {
            Method method = owner.getClass().getMethod(name);
            method.setAccessible(true);
            method.invoke(owner);
        }

        private Object logInfo(Intent intent) {
            Serializable extra = intent.getSerializableExtra("notification_info");
            return extra;
        }
    }

    /** Keeps the host application context without exposing a new public provider API. */
    private static final class WatchDiagnosticsContextHolder {
        private static volatile Context application;

        static void set(Context context) {
            application = context.getApplicationContext();
        }

        static Context application() {
            return application;
        }

        static void clear() {
            application = null;
        }
    }
}
