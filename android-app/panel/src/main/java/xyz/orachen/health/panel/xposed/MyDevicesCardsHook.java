package xyz.orachen.health.panel.xposed;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import xyz.orachen.health.panel.WatchDeviceSpaceModel;

/** Routes taps on HP's virtual Device Space card to Health Panel without touching other cards. */
final class MyDevicesCardsHook {
    private static final String TAG = "HealthPanelMyDevicesCards";
    private static final String ACTION =
            "com.oplus.mydevices.quickapp.action.QuickAppCardAction";

    private MyDevicesCardsHook() {}

    static Runnable install(
            XposedInterface module, ClassLoader loader, String ownerPackage)
            throws ReflectiveOperationException {
        MyDevicesWatchPanel watchPanel =
                new MyDevicesWatchPanel(module, loader, ownerPackage);
        State state = new State(ownerPackage, watchPanel);

        Class<?> applicationClass =
                Class.forName("android.app.Application", false, loader);
        Method onCreate = applicationClass.getDeclaredMethod("onCreate");
        hook(module, onCreate, "hp.mydevices.cards.application").intercept(chain -> {
            Object result = chain.proceed();
            Object instance = chain.getThisObject();
            if (instance instanceof Application
                    && instance.getClass().getClassLoader() == loader) {
                state.attach(((Application) instance).getApplicationContext());
                watchPanel.attach((Application) instance);
            }
            return result;
        });
        try {
            installQuickAction(module, loader, state);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Quick App card action hook unavailable", unavailable);
        }
        try {
            installQuickAppProvider(module, loader, state);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Quick App card provider hook unavailable", unavailable);
        }
        try {
            installHomeCardTouch(module, loader, state);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Home card touch hook unavailable", unavailable);
        }
        try {
            installDesktopTrampoline(module, loader, state);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Desktop card trampoline hook unavailable", unavailable);
        }
        try {
            installDesktopProvider(module, loader, state);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Desktop card provider hook unavailable", unavailable);
        }
        Log.i(TAG, "MyDevices card tap bridge ready");
        return watchPanel::releaseHooks;
    }

    private static void installQuickAction(
            XposedInterface module, ClassLoader loader, State state)
            throws ReflectiveOperationException {
        Class<?> actionClass = Class.forName(ACTION, false, loader);
        Method jump = uniqueJumpMethod(actionClass);
        hook(module, jump, "hp.mydevices.cards.open").intercept(chain -> {
            Object raw = chain.getArg(0);
            if (!isVirtualDeviceId(raw)) return chain.proceed();
            state.open(null, "QUICK_ACTION", (String) raw);
            return new Bundle();
        });
    }

    private static void installQuickAppProvider(
            XposedInterface module, ClassLoader loader, State state)
            throws ReflectiveOperationException {
        Class<?> provider = Class.forName(
                "com.oplus.mydevices.quickapp.provider.DeviceQuickAppCardWidgetProvider",
                false,
                loader);
        Method jump = provider.getDeclaredMethod(
                "handleJumpDeviceDetail", String.class, Bundle.class);
        if (jump.getReturnType() != Bundle.class || Modifier.isStatic(jump.getModifiers())) {
            throw new NoSuchMethodException("Quick App provider tap contract changed");
        }
        hook(module, jump, "hp.mydevices.cards.quick-provider").intercept(chain -> {
            Object raw = chain.getArg(1);
            if (raw instanceof Bundle) {
                Object id = ((Bundle) raw).getString("deviceId");
                if (isVirtualDeviceId(id)) {
                    state.open(null, "QUICK_PROVIDER", (String) id);
                    return new Bundle();
                }
            }
            return chain.proceed();
        });
    }

    private static void installHomeCardTouch(
            XposedInterface module, ClassLoader loader, State state)
            throws ReflectiveOperationException {
        Class<?> card = Class.forName(
                "com.oplus.mydevices.deviceui.devicecard.view.homecard.HomeCardView",
                false,
                loader);
        Method dispatch = card.getDeclaredMethod(
                "dispatchTouchEvent", MotionEvent.class);
        Map<View, TapState> taps = Collections.synchronizedMap(
                new WeakHashMap<>());
        hook(module, dispatch, "hp.mydevices.cards.home-touch").intercept(chain -> {
            Object rawView = chain.getThisObject();
            Object rawEvent = chain.getArg(0);
            if (!(rawView instanceof View) || !(rawEvent instanceof MotionEvent)) {
                return chain.proceed();
            }
            View view = (View) rawView;
            MotionEvent event = (MotionEvent) rawEvent;
            TapState tap = taps.computeIfAbsent(view, ignored -> new TapState());
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                ViewConfiguration configuration =
                        ViewConfiguration.get(view.getContext());
                tap.down(
                        event.getDownTime(),
                        event.getX(),
                        event.getY(),
                        findDeviceId(view),
                        configuration.getScaledTouchSlop(),
                        ViewConfiguration.getLongPressTimeout());
            } else if (action == MotionEvent.ACTION_MOVE) {
                tap.move(event.getX(), event.getY(), event.getPointerCount());
            } else if (action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_DOWN
                    || action == MotionEvent.ACTION_POINTER_UP) {
                tap.cancel();
            } else if (action == MotionEvent.ACTION_UP) {
                long now = SystemClock.uptimeMillis();
                String deviceId = findDeviceId(view);
                if (tap.isTap(
                        event.getDownTime(),
                        event.getEventTime(),
                        now,
                        event.getX(),
                        event.getY(),
                        event.getPointerCount(),
                        deviceId)) {
                    MotionEvent cancel = MotionEvent.obtain(event);
                    try {
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        chain.proceed(new Object[]{cancel});
                    } finally {
                        cancel.recycle();
                    }
                    tap.consumed(now);
                    state.open(view.getContext(), "HOME_TOUCH", deviceId);
                    return Boolean.TRUE;
                }
                tap.cancel();
            }
            return chain.proceed();
        });
    }

    private static void installDesktopTrampoline(
            XposedInterface module, ClassLoader loader, State state)
            throws ReflectiveOperationException {
        Class<?> activity = Class.forName(
                "com.oplus.mydevices.remotecards.quickcardTmpActivity.QuickCardTmpActivity",
                false,
                loader);
        Class<?> device = Class.forName(
                "com.oplus.mydevices.domain.ports.device.IDevice", false, loader);
        Class<?> spec = Class.forName(
                "com.oplus.mydevices.domain.entities.model.CardSpec", false, loader);
        Method tap = null;
        for (Method method : activity.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (method.getReturnType() == void.class
                    && !Modifier.isStatic(method.getModifiers())
                    && parameters.length == 3
                    && parameters[0].isAssignableFrom(device)
                    && parameters[1].isAssignableFrom(spec)
                    && parameters[2] == int.class) {
                if (tap != null) {
                    throw new NoSuchMethodException("Ambiguous desktop card tap");
                }
                tap = method;
            }
        }
        if (tap == null) throw new NoSuchMethodException("Desktop card tap unavailable");
        Method getId = device.getMethod("getMyDeviceId");
        Method target = tap;
        hook(module, target, "hp.mydevices.cards.desktop-activity").intercept(chain -> {
            Object rawDevice = chain.getArg(0);
            Object rawId = rawDevice == null
                    ? null : invoke(getId, rawDevice);
            if (isVirtualDeviceId(rawId)) {
                Context context = chain.getThisObject() instanceof Context
                        ? (Context) chain.getThisObject() : null;
                state.open(context, "DESKTOP_ACTIVITY", (String) rawId);
                return null;
            }
            return chain.proceed();
        });
    }

    private static void installDesktopProvider(
            XposedInterface module, ClassLoader loader, State state)
            throws ReflectiveOperationException {
        Class<?> provider = Class.forName(
                "com.oplus.mydevices.remotecards.provider.DeviceCardWidgetProvider",
                false,
                loader);
        Method call = provider.getDeclaredMethod(
                "processCall", String.class, String.class, Bundle.class);
        hook(module, call, "hp.mydevices.cards.desktop-provider").intercept(chain -> {
            if ("com.oplus.mydevices.startPanel".equals(chain.getArg(0))
                    && chain.getArg(2) instanceof Bundle) {
                Object id = ((Bundle) chain.getArg(2)).getString(
                        "com.oplus.cardparser.params.deviceId");
                if (isVirtualDeviceId(id)) {
                    state.open(null, "DESKTOP_PROVIDER", (String) id);
                    return new Bundle();
                }
            }
            return chain.proceed();
        });
    }

    private static Method uniqueJumpMethod(Class<?> actionClass)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : actionClass.getDeclaredMethods()) {
            int flags = method.getModifiers();
            if (method.getName().equals("A")
                    && method.getReturnType() == Bundle.class
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == String.class
                    && Modifier.isPublic(flags)
                    && !Modifier.isStatic(flags)
                    && !method.isSynthetic()) {
                if (found != null) {
                    throw new NoSuchMethodException("Ambiguous MyDevices card tap shape");
                }
                found = method;
            }
        }
        if (found == null) throw new NoSuchMethodException("MyDevices card tap shape");
        return found;
    }

    private static XposedInterface.HookBuilder hook(
            XposedInterface module, Method method, String id) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        return builder;
    }

    private static final class State {
        private final String ownerPackage;
        private final MyDevicesWatchPanel panel;
        private volatile Context app;

        State(String ownerPackage, MyDevicesWatchPanel panel) {
            this.ownerPackage = ownerPackage;
            this.panel = panel;
        }

        void attach(Context context) {
            app = context.getApplicationContext();
        }

        boolean open(Context source, String route, String deviceId) {
            Context context = app != null ? app : source;
            if (context == null) return false;
            boolean opened = panel.open(context, deviceId, route);
            Log.i(TAG, "Device Space native panel route=" + route
                    + " opened=" + opened);
            return opened;
        }
    }

    private static boolean isVirtualDeviceId(Object value) {
        return value instanceof String
                && ((String) value).startsWith(
                        WatchDeviceSpaceModel.DEVICE_ID_PREFIX);
    }

    private static String findDeviceId(View view) {
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != String.class) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(view);
                    if (isVirtualDeviceId(value)) return (String) value;
                } catch (ReflectiveOperationException | RuntimeException ignored) {}
            }
        }
        return null;
    }

    private static Object invoke(Method method, Object receiver) {
        try {
            return method.invoke(receiver);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static final class TapState {
        private static final long REPEAT_GUARD_MS = 600L;
        private boolean tracking;
        private boolean moved;
        private float downX;
        private float downY;
        private long downTime;
        private String deviceId;
        private int touchSlop;
        private int longPressTimeout;
        private long lastOpenAt = -REPEAT_GUARD_MS;

        void down(
                long downTime,
                float x,
                float y,
                String deviceId,
                int touchSlop,
                int longPressTimeout) {
            this.tracking = deviceId != null;
            this.moved = false;
            this.downTime = downTime;
            this.downX = x;
            this.downY = y;
            this.deviceId = deviceId;
            this.touchSlop = touchSlop;
            this.longPressTimeout = longPressTimeout;
        }

        void move(float x, float y, int pointerCount) {
            if (!tracking) return;
            if (pointerCount != 1) {
                cancel();
                return;
            }
            float dx = x - downX;
            float dy = y - downY;
            if (dx * dx + dy * dy > (float) touchSlop * touchSlop) moved = true;
        }

        void cancel() {
            tracking = false;
        }

        boolean isTap(
                long eventDownTime,
                long eventTime,
                long now,
                float x,
                float y,
                int pointerCount,
                String currentDeviceId) {
            if (!tracking || moved || pointerCount != 1 || eventDownTime != downTime) {
                return false;
            }
            if (deviceId == null || !deviceId.equals(currentDeviceId)) return false;
            float dx = x - downX;
            float dy = y - downY;
            if (dx * dx + dy * dy > (float) touchSlop * touchSlop) return false;
            long duration = eventTime - downTime;
            if (duration < 0 || duration >= longPressTimeout) return false;
            return now - lastOpenAt >= REPEAT_GUARD_MS;
        }

        void consumed(long now) {
            tracking = false;
            lastOpenAt = now;
        }
    }
}
