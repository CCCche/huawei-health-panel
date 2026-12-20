package xyz.orachen.health.panel.xposed;

import android.app.Application;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Observes ColorOS Pantanal UMS decision rows inside the UMS process and hands a bounded snapshot
 * to HP's own watch transport. It never hooks SystemUI and never talks to Huawei Health.
 */
final class UmsFluidHook {
    private static final String TAG = "HealthPanelUmsHook";
    private static final String UMS_PACKAGE = "com.oplus.pantanal.ums";
    private static final String STRATEGY_CLASS =
            "com.oplus.pantanal.ums.cardservice.valueobject.strategy.g";
    private static final String CARD_IDENTIFY =
            "com.oplus.pantanal.ums.cardservice.valueobject.CardIdentify";
    private static final Uri DECISION_URI =
            Uri.parse("content://com.oplus.pantanal.ums.decision/systemui/services");
    private static final int MAX_CARDS = 32;
    private static final long POLL_MS = 2_000L;
    private static final long HEARTBEAT_MS = 10_000L;

    private UmsFluidHook() {}

    static Runnable install(
            XposedInterface module, ClassLoader loader, String ownerPackage)
            throws ReflectiveOperationException {
        Class<?> application = Class.forName("android.app.Application", false, loader);
        Method onCreate = application.getDeclaredMethod("onCreate");
        Bridge bridge = new Bridge(ownerPackage, loader);
        module.hook(onCreate).intercept(chain -> {
            Object result = chain.proceed();
            Object instance = chain.getThisObject();
            if (instance instanceof Application &&
                    instance.getClass().getClassLoader() == loader) {
                bridge.attach((Application) instance);
            }
            return result;
        });
        installStrategyHooks(module, loader, bridge);
        installCardCallbacks(module, loader, bridge);
        bridge.attachCurrent(loader);
        Log.i(TAG, "UMS hook armed");
        return bridge::close;
    }

    private static void installCardCallbacks(
            XposedInterface module, ClassLoader loader, Bridge bridge) {
        try {
            Class<?> provider = Class.forName(
                    "com.oplus.pantanal.ums.cardservice.provider.CardServiceServerProvider",
                    false,
                    loader);
            Method call = provider.getDeclaredMethod(
                    "call", String.class, String.class, Bundle.class);
            module.hook(call).intercept(chain -> {
                Object method = chain.getArg(0);
                if ("callback".equals(method)) {
                    Bundle values = bundle(chain.getArg(2));
                    if (values != null) {
                        String callbackId = values.getString("RESULT_CALLBACK_ID");
                        byte[] payload = values.getByteArray("RESULT_CALLBACK_DATA");
                        if (callbackId != null && callbackId.length() <= 256 &&
                                payload != null && payload.length > 0 &&
                                payload.length <= 65_536) {
                            bridge.postCardCallback(callbackId, payload.clone());
                        }
                    }
                }
                return chain.proceed();
            });
        } catch (Throwable unavailable) {
            Log.w(TAG, "UMS card callback hooks unavailable", unavailable);
        }
    }

    private static Bundle bundle(Object value) {
        return value instanceof Bundle ? (Bundle) value : null;
    }

    private static void installStrategyHooks(
            XposedInterface module, ClassLoader loader, Bridge bridge) {
        try {
            Class<?> strategy = Class.forName(STRATEGY_CLASS, false, loader);
            Class<?> cardIdentify = Class.forName(CARD_IDENTIFY, false, loader);
            Method push = null;
            Method remove = null;
            for (Method method : strategy.getDeclaredMethods()) {
                if (method.isSynthetic() || java.lang.reflect.Modifier.isStatic(
                        method.getModifiers()) || method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length == 3 &&
                        parameters[0] == cardIdentify &&
                        parameters[1] == byte[].class) {
                    push = method;
                } else if (parameters.length == 1 && parameters[0] == cardIdentify) {
                    remove = method;
                }
            }
            if (push == null || remove == null) {
                Log.w(TAG, "UMS strategy methods unavailable; polling remains active");
                return;
            }
            module.hook(push).intercept(chain -> {
                Object identifier = chain.getArg(0);
                Object payload = chain.getArg(1);
                if (identifier != null && payload instanceof byte[]) {
                    byte[] bytes = (byte[]) payload;
                    bridge.postPush(
                            callInt(identifier, "getCardType", -1),
                            callString(identifier, "getWidgetCode"),
                            bytes.clone());
                }
                return chain.proceed();
            });
            module.hook(remove).intercept(chain -> {
                bridge.postRemove();
                return chain.proceed();
            });
            Log.i(TAG, "UMS strategy push/remove hooks installed");
        } catch (Throwable unavailable) {
            Log.w(TAG, "UMS strategy hooks unavailable; polling remains active", unavailable);
        }
    }

    private static int callInt(Object target, String name, int fallback) {
        try {
            Object value = target.getClass().getMethod(name).invoke(target);
            return value instanceof Number ? ((Number) value).intValue() : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String callString(Object target, String name) {
        try {
            Object value = target.getClass().getMethod(name).invoke(target);
            return value instanceof String ? (String) value : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static final class Bridge {
        private final String ownerPackage;
        private final UmsPushDecoder pushDecoder;
        private final Object attachLock = new Object();
        private volatile long lastNavigationServiceId;
        private volatile String lastNavigationInstance = "";
        private volatile String lastNavigationPackage = "";
        private HandlerThread thread;
        private Handler worker;
        private Context app;
        private ContentObserver observer;
        private ScanLoop scanLoop;
        private boolean attached;

        Bridge(String ownerPackage, ClassLoader loader) {
            this.ownerPackage = ownerPackage;
            this.pushDecoder = new UmsPushDecoder(loader);
        }

        void postPush(int cardType, String widgetCode, byte[] payload) {
            Handler handler = worker;
            if (handler == null) return;
            handler.post(() -> handlePush(cardType, widgetCode, payload));
        }

        void postCardCallback(String callbackId, byte[] payload) {
            Handler handler = worker;
            if (handler == null) return;
            handler.post(() -> handleCardCallback(callbackId, payload));
        }

        void postRemove() {
            Handler handler = worker;
            if (handler == null) return;
            handler.post(() -> requestScan(150L));
        }

        void attachCurrent(ClassLoader loader) {
            try {
                Class<?> activityThread =
                        Class.forName("android.app.ActivityThread", false, loader);
                Method current = activityThread.getDeclaredMethod("currentApplication");
                current.setAccessible(true);
                Object instance = current.invoke(null);
                if (instance instanceof Application) {
                    attach((Application) instance);
                }
            } catch (Throwable unavailable) {
                Log.d(TAG, "Current application not ready during UMS attach");
            }
        }

        void attach(Application application) {
            synchronized (attachLock) {
                if (attached) return;
                attached = true;
                app = application.getApplicationContext();
                thread = new HandlerThread("HealthPanel-UMS", 0);
                thread.start();
                worker = new Handler(thread.getLooper());
                scanLoop = new ScanLoop();
                observer = new ContentObserver(worker) {
                    @Override
                    public void onChange(boolean selfChange) {
                        requestScan(150L);
                    }

                    @Override
                    public void onChange(boolean selfChange, Uri uri) {
                        requestScan(150L);
                    }
                };
                try {
                    app.getContentResolver().registerContentObserver(
                            DECISION_URI, true, observer);
                } catch (RuntimeException unavailable) {
                    Log.w(TAG, "Unable to observe UMS decisions", unavailable);
                }
                worker.post(scanLoop);
                Log.i(TAG, "UMS bridge attached");
            }
        }

        void close() {
            synchronized (attachLock) {
                if (observer != null && app != null) {
                    try {
                        app.getContentResolver().unregisterContentObserver(observer);
                    } catch (RuntimeException ignored) {}
                }
                observer = null;
                Handler handler = worker;
                if (handler != null) handler.removeCallbacksAndMessages(null);
                scanLoop = null;
                worker = null;
                HandlerThread previousThread = thread;
                thread = null;
                if (previousThread != null) previousThread.quitSafely();
                app = null;
                attached = false;
            }
        }

        private void requestScan(long delayMs) {
            Handler handler = worker;
            ScanLoop loop = scanLoop;
            if (handler == null || loop == null) return;
            handler.removeCallbacks(loop);
            handler.postDelayed(loop, delayMs);
        }

        private final class ScanLoop implements Runnable {
            private String lastSignature = "";
            private long lastSentElapsed = -HEARTBEAT_MS;

            @Override
            public void run() {
                Handler handler = worker;
                if (handler == null) return;
                boolean failed = false;
                try {
                    ArrayList<Bundle> snapshot = readSnapshot();
                    String signature = signature(snapshot);
                    long now = SystemClock.elapsedRealtime();
                    boolean changed = !signature.equals(lastSignature);
                    boolean heartbeat = !snapshot.isEmpty() &&
                            now - lastSentElapsed >= HEARTBEAT_MS;
                    if (changed || heartbeat) {
                        boolean accepted = sendToHp(snapshot);
                        if (accepted) {
                            lastSignature = signature;
                            lastSentElapsed = now;
                        }
                    }
                } catch (RuntimeException | LinkageError failure) {
                    failed = true;
                    Log.w(TAG, "UMS scan failed", failure);
                } finally {
                    if (!failed) handler.postDelayed(this, POLL_MS);
                    else handler.postDelayed(this, 5_000L);
                }
            }
        }

        private ArrayList<Bundle> readSnapshot() {
            ArrayList<Bundle> cards = new ArrayList<>();
            Context context = app;
            if (context == null) return cards;
            Cursor cursor = context.getContentResolver().query(
                    DECISION_URI, null, null, null, null);
            if (cursor == null) return cards;
            try {
                int service = column(cursor, "serviceId", "service_id");
                int instance = column(
                        cursor, "serviceInstanceId", "service_instance_id");
                int instanceFallback = column(cursor, "instanceId", "instance_id");
                int host = column(cursor, "hostPackage", "host_package");
                int domain = column(cursor, "domain");
                int subDomain = column(cursor, "subDomain", "sub_domain");
                int business = column(cursor, "businessData", "business_data");
                int param = column(cursor, "param");
                int seedlingOptions = column(
                        cursor, "seedlingCardOptions", "seedling_card_options");
                int available = column(cursor, "available");
                if (service < 0 || instance < 0) return cards;

                LinkedHashMap<String, Bundle> unique = new LinkedHashMap<>();
                long navigationService = 0L;
                String navigationInstance = "";
                String navigationPackage = "";
                while (cursor.moveToNext() && unique.size() < MAX_CARDS) {
                    if (available >= 0 && valueLong(cursor, available) == 0L) continue;
                    long serviceId = valueLong(cursor, service);
                    String serviceInstance = valueString(cursor, instance);
                    if (serviceInstance.trim().isEmpty()) {
                        serviceInstance = valueString(cursor, instanceFallback);
                    }
                    String effectiveInstance = serviceInstance.trim().isEmpty()
                            ? "0"
                            : serviceInstance.trim();
                    UmsFluidParser.Card card = UmsFluidParser.parseRow(
                            serviceId,
                            effectiveInstance,
                            valueString(cursor, host),
                            valueString(cursor, domain),
                            valueString(cursor, subDomain),
                            valueString(cursor, business),
                            valueString(cursor, param),
                            valueString(cursor, seedlingOptions));
                    if (card == null || unique.containsKey(card.key)) continue;
                    if ("com.autonavi.minimap".equals(card.packageName) &&
                            "QUEUE".equals(card.eventType)) {
                        navigationService = serviceId;
                        navigationInstance = effectiveInstance;
                        navigationPackage = card.packageName;
                    }
                    unique.put(card.key, bundleFor(card));
                }
                lastNavigationServiceId = navigationService;
                lastNavigationInstance = navigationInstance;
                lastNavigationPackage = navigationPackage;
                cards.addAll(unique.values());
            } finally {
                cursor.close();
            }
            return cards;
        }

        private void handlePush(int cardType, String widgetCode, byte[] raw) {
            if (raw == null || raw.length == 0 || raw.length > 65_536) return;
            UmsPushDecoder.Data decoded = pushDecoder.decode(raw);
            if (decoded == null) {
                Log.d(TAG, "UMS push payload not decodable type=" + cardType);
                return;
            }
            UmsFluidParser.Card card = UmsFluidParser.parseNavigationPush(
                    cardType,
                    decoded.cardId,
                    widgetCode,
                    decoded.layoutName,
                    decoded.cardName,
                    decoded.json,
                    lastNavigationServiceId,
                    lastNavigationInstance,
                    lastNavigationPackage);
            if (card == null) return;
            boolean accepted = dispatchCard(card);
            Log.i(
                    TAG,
                    "UMS live push type=" + cardType +
                            " key=" + card.key +
                            " event=" + card.eventType +
                            " progress=" + card.progress +
                            " accepted=" + accepted);
        }

        private void handleCardCallback(String callbackId, byte[] raw) {
            if (raw == null || raw.length == 0 || raw.length > 65_536) return;
            UmsPushDecoder.Data decoded = pushDecoder.decode(raw);
            if (decoded == null) return;
            UmsFluidParser.Card card = UmsFluidParser.parseCardCallback(
                    callbackId,
                    decoded.json);
            if (card == null) return;
            boolean accepted = dispatchCard(card);
            Log.i(
                    TAG,
                    "UMS taxi callback key=" + card.key +
                            " event=" + card.eventType +
                            " progress=" + card.progress +
                            " accepted=" + accepted);
        }

        private boolean dispatchCard(UmsFluidParser.Card card) {
            ArrayList<Bundle> one = new ArrayList<>();
            one.add(bundleFor(card));
            Bundle request = new Bundle();
            request.putParcelableArrayList(
                    WatchReminderBridgeContract.EXTRA_LIVE_CARDS, one);
            return callHp(
                    WatchReminderBridgeContract.METHOD_LIVE_UPSERT, request);
        }

        private boolean sendToHp(ArrayList<Bundle> snapshot) {
            Bundle request = new Bundle();
            request.putParcelableArrayList(
                    WatchReminderBridgeContract.EXTRA_LIVE_CARDS, snapshot);
            return callHp(WatchReminderBridgeContract.METHOD_LIVE_SYNC, request);
        }

        private boolean callHp(String method, Bundle request) {
            Context context = app;
            if (context == null) return false;
            Bundle response = context.getContentResolver().call(
                    Uri.parse("content://" + ownerPackage + ".reminder"),
                    method,
                    null,
                    request);
            return response != null && response.getBoolean("accepted", false);
        }

        private Bundle bundleFor(UmsFluidParser.Card card) {
            Bundle item = new Bundle();
            item.putString(WatchReminderBridgeContract.EXTRA_LIVE_KEY, card.key);
            item.putString(WatchReminderBridgeContract.EXTRA_LIVE_PACKAGE, card.packageName);
            item.putString(WatchReminderBridgeContract.EXTRA_LIVE_TITLE, card.title);
            item.putString(WatchReminderBridgeContract.EXTRA_LIVE_TEXT, card.text);
            item.putString(
                    WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_TITLE,
                    card.capsuleTitle);
            item.putString(
                    WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_CONTENT,
                    card.capsuleContent);
            item.putString(WatchReminderBridgeContract.EXTRA_LIVE_EVENT, card.eventType);
            item.putInt(WatchReminderBridgeContract.EXTRA_LIVE_PROGRESS, card.progress);
            return item;
        }

        private static String signature(ArrayList<Bundle> snapshot) {
            StringBuilder result = new StringBuilder();
            for (Bundle item : snapshot) {
                result.append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_KEY, ""))
                        .append('\u001f')
                        .append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_TITLE, ""))
                        .append('\u001f')
                        .append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_TEXT, ""))
                        .append('\u001f')
                        .append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_TITLE, ""))
                        .append('\u001f')
                        .append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_CONTENT, ""))
                        .append('\u001f')
                        .append(item.getString(
                                WatchReminderBridgeContract.EXTRA_LIVE_EVENT, ""))
                        .append('\u001f')
                        .append(item.getInt(
                                WatchReminderBridgeContract.EXTRA_LIVE_PROGRESS, -1))
                        .append('\u001e');
            }
            return Integer.toHexString(result.toString().hashCode()) + ":" +
                    snapshot.size();
        }

        private static int column(Cursor cursor, String... names) {
            for (String name : names) {
                int index = cursor.getColumnIndex(name);
                if (index >= 0) return index;
            }
            return -1;
        }

        private static String valueString(Cursor cursor, int index) {
            if (index < 0) return "";
            try {
                String value = cursor.getString(index);
                return value == null ? "" : value;
            } catch (RuntimeException ignored) {
                return "";
            }
        }

        private static long valueLong(Cursor cursor, int index) {
            if (index < 0) return 0L;
            try {
                return cursor.getLong(index);
            } catch (RuntimeException ignored) {
                try {
                    return Long.parseLong(cursor.getString(index));
                } catch (RuntimeException invalid) {
                    return 0L;
                }
            }
        }
    }
}
