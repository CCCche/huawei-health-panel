package xyz.orachen.health.panel.xposed;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import io.github.libxposed.api.XposedInterface;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import xyz.orachen.health.panel.WatchDeviceSpaceModel;

/**
 * Renders the native MyDevices watch-detail bottom sheet for this module's virtual watch.
 *
 * MyDevices normally asks its Bluetooth plugin for a detail fragment. For a synthetic watch there
 * is no such plugin, so d0() receives a small provider that returns the host's own PluginBaseFragment.
 * The host still owns the bottom sheet, toolbar, blur and lifecycle. Only the watch header, image,
 * status, battery and link rows are populated with Health Panel's data.
 */
final class MyDevicesWatchPanel {
    private static final String TAG = "HealthPanelMyDevicesPanel";
    private static final String HOST_CLASS =
            "com.oplus.mydevices.bluetooth.PluginPanelHostActivity";
    private static final String BASE_FRAGMENT =
            "com.heytap.mydevices.sdk.panel.host.ui.PluginBaseFragment";
    private static final String LINKS_FRAGMENT =
            "com.heytap.mydevices.plugin.bluetooth.fragment.BtDetailPageFragment";
    private static final String PREFERENCES_CACHE =
            "healthpanel_mydevices_cache_v1";
    private static final String ICON_PREFIX = "healthpanel_watch_icon_";
    private static final int MAX_ICON_BYTES = 200 * 1024;
    private static final String NATIVE_PANEL_ACTION =
            "com.oplus.mydevices.ACTION_DEVICE_DETAILED_PANEL";

    private final XposedInterface module;
    private final ClassLoader loader;
    private final String ownerPackage;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<XposedInterface.HookHandle> hooks = new ArrayList<>();
    private final Map<Activity, PanelSession> sessions = new HashMap<>();
    private final IdentityHashMap<Object, PanelSession> fragments =
            new IdentityHashMap<>();
    private final IdentityHashMap<Object, PanelSession> links =
            new IdentityHashMap<>();

    private volatile Context app;
    private volatile boolean installed;
    private volatile WatchDeviceSpaceModel.Snapshot snapshot;
    private volatile Bitmap watchImage;
    private BroadcastReceiver syncReceiver;

    private Class<?> hostClass;
    private Class<?> baseClass;
    private Class<?> linksClass;
    private Class<?> cardClass;
    private Class<?> preferenceClass;
    private Class<?> preferenceGroupClass;
    private Class<?> clickListenerClass;
    private Class<?> jumpPreferenceClass;
    private Method cardSetName;
    private Method cardSetStatus;
    private Method cardSetBattery;
    private Object connectedState;
    private Object disconnectedState;
    private int layoutDetail;
    private int idDeviceCard;
    private int idConnectStrip;
    private int idPanelConnectHost;
    private int defaultWatchDrawable;
    private int xmlLinks;

    MyDevicesWatchPanel(
            XposedInterface module, ClassLoader loader, String ownerPackage) {
        this.module = module;
        this.loader = loader;
        this.ownerPackage = ownerPackage;
    }

    void attach(Context context) {
        if (installed) return;
        synchronized (this) {
            if (installed) return;
            app = context.getApplicationContext();
            try {
                install();
                installed = true;
                Log.i(TAG, "native watch panel ready");
            } catch (Throwable unavailable) {
                releaseHooks();
                watchImage = null;
                snapshot = null;
                Log.w(TAG, "native watch panel unavailable", unavailable);
            }
        }
    }

    boolean open(Context source, String deviceId, String route) {
        if (!installed
                || deviceId == null
                || !deviceId.startsWith(
                        WatchDeviceSpaceModel.DEVICE_ID_PREFIX)) {
            return false;
        }
        Context base = source != null ? source : app;
        if (base == null) return false;
        WatchDeviceSpaceModel.Snapshot current = snapshot;
        String title = current == null
                ? "HUAWEI WATCH"
                : WatchDeviceSpaceModel.sanitizeDisplayName(
                        current.watchName());
        Intent intent = new Intent(NATIVE_PANEL_ACTION)
                .setClassName(app.getPackageName(), HOST_CLASS)
                .putExtra("device_id", deviceId)
                .putExtra("device_mac_info", deviceId)
                .putExtra("device_title", title)
                .putExtra("model_id", "OW19W3")
                .putExtra("device_type", "WATCH")
                .putExtra("bundle_test", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Runnable launch = () -> {
            try {
                base.startActivity(intent);
                Log.i(TAG, "native watch panel opened route=" + route);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "unable to open native watch panel route=" + route,
                        unavailable);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            launch.run();
        } else {
            main.post(launch);
        }
        return true;
    }

    private void install() throws ReflectiveOperationException {
        hostClass = load(HOST_CLASS);
        baseClass = load(BASE_FRAGMENT);
        linksClass = load(LINKS_FRAGMENT);
        cardClass = load("com.oplus.mydevices.bluetooth.BlueToothCardView");
        preferenceClass = load("androidx.preference.Preference");
        preferenceGroupClass = load("androidx.preference.PreferenceGroup");
        clickListenerClass = load("androidx.preference.Preference$d");
        jumpPreferenceClass = load("com.coui.appcompat.preference.COUIJumpPreference");
        Class<?> connectState = load(
                "com.oplus.mydevices.domain.entities.device.ConnectState");
        connectedState = connectState.getField("CONNECTED").get(null);
        disconnectedState = connectState.getField("DISCONNECTED").get(null);
        cardSetName = cardClass.getMethod("setDeviceName", String.class);
        cardSetStatus = cardClass.getMethod("setConnectStatus", connectState);
        cardSetBattery = cardClass.getMethod("setBatteryPower", int.class);
        layoutDetail = resource("layout", "fragment_bluetooth_device_detail_page");
        idDeviceCard = resource("id", "bt_device_card");
        idConnectStrip = resource("id", "fl_connect_layout");
        idPanelConnectHost = resource("id", "panel_connect_host");
        defaultWatchDrawable = resource("drawable", "default_watch");
        xmlLinks = resource("xml", "preference_bt_detail_links");

        loadCachedHeader();
        registerSyncReceiver();
        installHostHook();
        installFragmentHooks();
        installLinksHooks();
        requestPull(false);
    }

    private void installHostHook() throws ReflectiveOperationException {
        Method providerGetter = hostClass.getDeclaredMethod("d0");
        Class<?> provider = providerGetter.getReturnType();
        if (!provider.isInterface() || provider.getClassLoader() != loader) {
            throw new NoSuchMethodException("MyDevices detail provider changed");
        }
        Method createFragment = provider.getMethod("createFragment");
        if (createFragment.getReturnType() != baseClass) {
            throw new NoSuchMethodException("MyDevices panel fragment contract changed");
        }
        hook(providerGetter, "hp.watchpanel.host.provider").intercept(chain -> {
            if (!(chain.getThisObject() instanceof Activity)) return chain.proceed();
            Activity activity = (Activity) chain.getThisObject();
            PanelSession session = sessionFor(activity);
            if (session == null) return chain.proceed();
            return Proxy.newProxyInstance(
                    loader,
                    new Class<?>[]{provider},
                    (proxy, method, args) -> {
                        if ("createFragment".equals(method.getName())
                                && method.getParameterCount() == 0) {
                            Object fragment = baseClass.getConstructor().newInstance();
                            fragments.put(fragment, session);
                            session.fragment = fragment;
                            return fragment;
                        }
                        return proxyObject(proxy, method, args);
                    });
        });
        Method destroy = hostClass.getDeclaredMethod("onDestroy");
        hook(destroy, "hp.watchpanel.host.destroy").intercept(chain -> {
            if (chain.getThisObject() instanceof Activity) {
                releaseSession((Activity) chain.getThisObject());
            }
            return chain.proceed();
        });
    }

    private void installFragmentHooks() throws ReflectiveOperationException {
        hook(baseClass.getDeclaredMethod("panelLayoutRes"),
                "hp.watchpanel.layout").intercept(chain -> {
                    if (!fragments.containsKey(chain.getThisObject())) {
                        return chain.proceed();
                    }
                    return layoutDetail;
                });
        hook(baseClass.getDeclaredMethod("shouldShowRemoveMenuItem"),
                "hp.watchpanel.remove-menu").intercept(chain -> {
                    if (fragments.containsKey(chain.getThisObject())) return false;
                    return chain.proceed();
                });
        for (String name : new String[]{
                "bindDeviceHeader", "bindDeviceStateContainer"}) {
            hook(baseClass.getDeclaredMethod(name),
                    "hp.watchpanel.header." + name).intercept(chain -> {
                        if (fragments.containsKey(chain.getThisObject())) return null;
                        return chain.proceed();
                    });
        }
        hook(baseClass.getDeclaredMethod(
                        "createLinksPreferenceFragment"),
                "hp.watchpanel.links").intercept(chain -> {
                    PanelSession session = fragments.get(chain.getThisObject());
                    if (session == null) return chain.proceed();
                    Object fragment = linksClass.getConstructor().newInstance();
                    links.put(fragment, session);
                    session.links = fragment;
                    return fragment;
                });
        hook(baseClass.getDeclaredMethod("bindPanelBodyViews", View.class),
                "hp.watchpanel.body").intercept(chain -> {
                    PanelSession session = fragments.get(chain.getThisObject());
                    View body = (View) chain.getArg(0);
                    if (session != null) {
                        View strip = body.findViewById(idConnectStrip);
                        if (strip != null
                                && strip.getParent() instanceof ViewGroup) {
                            ((ViewGroup) strip.getParent()).removeView(strip);
                        }
                    }
                    Object result = chain.proceed();
                    if (session != null) bindBody(session, body);
                    return result;
                });
        for (String name : new String[]{"initView", "onPanelContentReloaded"}) {
            Class<?>[] types = "initView".equals(name)
                    ? new Class<?>[]{View.class} : new Class<?>[0];
            hook(baseClass.getDeclaredMethod(name, types),
                    "hp.watchpanel.render." + name).intercept(chain -> {
                        Object result = chain.proceed();
                        PanelSession session = fragments.get(chain.getThisObject());
                        if (session != null) {
                            main.post(() -> renderSession(session));
                        }
                        return result;
                    });
        }
        hook(baseClass.getDeclaredMethod("onDestroyView"),
                "hp.watchpanel.destroy-view").intercept(chain -> {
                    PanelSession session = fragments.get(chain.getThisObject());
                    if (session != null) {
                        session.body = null;
                        session.card = null;
                        session.image = null;
                    }
                    return chain.proceed();
                });
    }

    private void installLinksHooks() throws ReflectiveOperationException {
        Class<?> parent = linksClass.getSuperclass();
        for (String name : new String[]{
                "onCreate", "onViewCreated", "onConfigurationChanged"}) {
            Method override = findDeclared(linksClass, name);
            Method parentMethod = parent.getMethod(
                    name, override.getParameterTypes());
            XposedInterface.Invoker<?, Method> invoker =
                    module.getInvoker(parentMethod);
            hook(override, "hp.watchpanel.links.lifecycle." + name).intercept(chain -> {
                if (!links.containsKey(chain.getThisObject())) {
                    return chain.proceed();
                }
                Object[] arguments =
                        new Object[override.getParameterCount()];
                for (int index = 0; index < arguments.length; index++) {
                    arguments[index] = chain.getArg(index);
                }
                return invoker.invokeSpecial(
                        chain.getThisObject(), arguments);
            });
        }
        Method preferences = linksClass.getDeclaredMethod(
                "onCreatePreferences", Bundle.class, String.class);
        hook(preferences, "hp.watchpanel.links.preferences").intercept(chain -> {
            PanelSession session = links.get(chain.getThisObject());
            if (session == null) return chain.proceed();
            Object fragment = chain.getThisObject();
            invoke(fragment, "setPreferencesFromResource",
                    new Class<?>[]{int.class, String.class}, xmlLinks, null);
            Object category = invoke(fragment, "findPreference",
                    new Class<?>[]{CharSequence.class}, "cat_bt_general");
            Object screen = invoke(fragment, "getPreferenceScreen",
                    new Class<?>[0]);
            if (category == null || screen == null) return null;
            preferenceGroupClass.getMethod("e1").invoke(screen);
            preferenceGroupClass.getMethod("e1").invoke(category);
            preferenceGroupClass.getMethod(
                    "W0", preferenceClass).invoke(screen, category);
            addLink(session, category, "Health Panel", "healthpanel_open", 0);
            addLink(session, category, "系统蓝牙",
                    "healthpanel_bluetooth", 1);
            return null;
        });
    }

    private void addLink(
            PanelSession session,
            Object category,
            String title,
            String key,
            int action) throws ReflectiveOperationException {
        Object preference = jumpPreferenceClass
                .getConstructor(Context.class)
                .newInstance(session.activity);
        preferenceClass.getMethod("D0", String.class).invoke(preference, key);
        preferenceClass.getMethod("O0", CharSequence.class)
                .invoke(preference, title);
        Object listener = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{clickListenerClass},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return proxyObject(proxy, method, args);
                    }
                    if (!session.valid()) return true;
                    if (action == 0) openOwner(session.activity);
                    else openBluetoothSettings(session.activity);
                    return true;
                });
        preferenceClass.getMethod("H0", clickListenerClass)
                .invoke(preference, listener);
        preferenceGroupClass.getMethod("W0", preferenceClass)
                .invoke(category, preference);
    }

    private void bindBody(PanelSession session, View body)
            throws ReflectiveOperationException {
        session.body = body;
        session.card = body.findViewById(idDeviceCard);
        if (session.card == null) {
            throw new IllegalStateException("Native watch card is missing");
        }
        session.image = (ImageView) cardClass.getField("g").get(session.card);
        for (int id : new int[]{idConnectStrip, idPanelConnectHost}) {
            View strip = body.findViewById(id);
            if (strip != null) strip.setVisibility(View.GONE);
        }
        renderSession(session);
    }

    private void renderSession(PanelSession session) {
        if (!session.valid() || session.card == null) return;
        WatchDeviceSpaceModel.Snapshot current = snapshot;
        try {
            cardSetName.invoke(
                    session.card,
                    current == null
                            ? "HUAWEI WATCH"
                            : WatchDeviceSpaceModel.sanitizeDisplayName(
                                    current.watchName()));
            boolean connected =
                    current != null && current.connected();
            cardSetStatus.invoke(
                    session.card,
                    connected ? connectedState : disconnectedState);
            int battery = connected
                    && current.batteryPercent() >= 0
                    && current.batteryPercent() <= 100
                    ? current.batteryPercent() : -1;
            cardSetBattery.invoke(session.card, battery);
            if (session.image != null) {
                Bitmap image = watchImage;
                if (image != null && !image.isRecycled()) {
                    session.image.setImageBitmap(image);
                } else {
                    session.image.setImageResource(defaultWatchDrawable);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            Log.w(TAG, "Unable to bind native watch panel", unavailable);
        }
    }

    private PanelSession sessionFor(Activity activity) {
        String deviceId = deviceId(activity.getIntent());
        if (deviceId == null) return null;
        PanelSession existing = sessions.get(activity);
        if (existing != null && deviceId.equals(existing.deviceId)) {
            return existing;
        }
        releaseSession(activity);
        PanelSession created = new PanelSession(activity, deviceId);
        sessions.put(activity, created);
        main.post(() -> requestPull(true));
        return created;
    }

    private void releaseSession(Activity activity) {
        PanelSession removed = sessions.remove(activity);
        if (removed == null) return;
        fragments.entrySet().removeIf(entry -> entry.getValue() == removed);
        links.entrySet().removeIf(entry -> entry.getValue() == removed);
    }

    private static String deviceId(Intent intent) {
        if (intent == null) return null;
        for (String key : new String[]{
                "device_id",
                "deviceId",
                "device_mac_info",
                "com.oplus.cardparser.params.deviceId"}) {
            String value = intent.getStringExtra(key);
            if (value != null
                    && value.startsWith(
                            WatchDeviceSpaceModel.DEVICE_ID_PREFIX)) {
                return value;
            }
        }
        return null;
    }

    private void registerSyncReceiver() {
        Context context = app;
        if (context == null) return;
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context source, Intent intent) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                            || !trustedSender(getSentFromUid())
                            || intent == null
                            || !(ownerPackage
                            + WatchDeviceSpaceModel.BROADCAST_SUFFIX)
                            .equals(intent.getAction())) {
                        return;
                    }
                    boolean enabled = intent.getBooleanExtra(
                            WatchDeviceSpaceModel.EXTRA_ENABLED, true);
                    WatchDeviceSpaceModel.Snapshot next = null;
                    byte[] icon = null;
                    if (enabled) {
                        String id = intent.getStringExtra(
                                WatchDeviceSpaceModel.EXTRA_DEVICE_ID);
                        next = new WatchDeviceSpaceModel.Snapshot(
                                id,
                                WatchDeviceSpaceModel.sanitizeDisplayName(
                                        intent.getStringExtra(
                                                WatchDeviceSpaceModel
                                                        .EXTRA_WATCH_NAME)),
                                intent.getBooleanExtra(
                                        WatchDeviceSpaceModel
                                                .EXTRA_CONNECTED,
                                        false),
                                Math.max(-1, Math.min(100,
                                        intent.getIntExtra(
                                                WatchDeviceSpaceModel
                                                        .EXTRA_BATTERY,
                                                -1))),
                                intent.getBooleanExtra(
                                        WatchDeviceSpaceModel
                                                .EXTRA_CHARGING,
                                        false),
                                Math.max(0L, intent.getLongExtra(
                                        WatchDeviceSpaceModel
                                                .EXTRA_UPDATED_AT,
                                        0L)));
                        if (!next.valid()) return;
                        icon = intent.getByteArrayExtra(
                                WatchDeviceSpaceModel.EXTRA_ICON_BYTES);
                    }
                    snapshot = next;
                    if (enabled && icon != null) {
                        setImage(icon);
                    }
                    renderAll();
                }
            };
            IntentFilter filter = new IntentFilter(
                    ownerPackage + WatchDeviceSpaceModel.BROADCAST_SUFFIX);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(
                        receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            syncReceiver = receiver;
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Unable to observe watch snapshots", unavailable);
        }
    }

    private boolean trustedSender(int uid) {
        Context context = app;
        if (context == null || uid < 0) return false;
        String[] packages =
                context.getPackageManager().getPackagesForUid(uid);
        if (packages == null) return false;
        for (String candidate : packages) {
            if (ownerPackage.equals(candidate)) return true;
        }
        return false;
    }

    private void loadCachedHeader() {
        Context context = app;
        if (context == null) return;
        try {
            SharedPreferences cache =
                    context.getSharedPreferences(
                            PREFERENCES_CACHE, Context.MODE_PRIVATE);
            WatchDeviceSpaceModel.Snapshot cached =
                    new WatchDeviceSpaceModel.Snapshot(
                            cache.getString("deviceId", ""),
                            cache.getString("watchName", ""),
                            cache.getBoolean("connected", false),
                            cache.getInt("battery", -1),
                            cache.getBoolean("charging", false),
                            cache.getLong("updatedAt", 0L));
            if (cached.valid()) snapshot = cached;
            File directory =
                    new File(context.getCacheDir(), "device_image");
            File newest = null;
            File[] files = directory.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (!file.isFile()
                            || !file.getName().startsWith(ICON_PREFIX)
                            || file.length() <= 12
                            || file.length() > MAX_ICON_BYTES) {
                        continue;
                    }
                    if (newest == null
                            || file.lastModified() > newest.lastModified()) {
                        newest = file;
                    }
                }
            }
            if (newest != null) {
                watchImage = BitmapFactory.decodeFile(
                        newest.getAbsolutePath());
            }
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Unable to restore cached watch header", unavailable);
        }
    }

    private void setImage(byte[] bytes) {
        if (bytes.length <= 12 || bytes.length > MAX_ICON_BYTES) return;
        if (!(bytes[0] == 'R' && bytes[1] == 'I'
                && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E'
                && bytes[10] == 'B' && bytes[11] == 'P')) {
            return;
        }
        Bitmap decoded = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.length);
        if (decoded != null) watchImage = decoded;
    }

    private void renderAll() {
        main.post(() -> {
            for (PanelSession session : new ArrayList<>(sessions.values())) {
                renderSession(session);
            }
        });
    }

    private void requestPull(boolean refresh) {
        Context context = app;
        if (context == null) return;
        try {
            Intent intent = new Intent(
                    ownerPackage + WatchDeviceSpaceModel.PULL_SUFFIX)
                    .setPackage(ownerPackage)
                    .putExtra(
                            WatchDeviceSpaceModel.EXTRA_REFRESH,
                            refresh);
            if (Build.VERSION.SDK_INT >= 34) {
                context.sendBroadcast(
                        intent,
                        null,
                        BroadcastOptions.makeBasic()
                                .setShareIdentityEnabled(true)
                                .toBundle());
            } else {
                context.sendBroadcast(intent);
            }
        } catch (RuntimeException ignored) {}
    }

    private void openOwner(Activity activity) {
        try {
            Intent launch = app.getPackageManager()
                    .getLaunchIntentForPackage(ownerPackage);
            if (launch == null) return;
            launch.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            activity.startActivity(launch);
            activity.finish();
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Unable to open Health Panel from watch panel",
                    unavailable);
        }
    }

    private void openBluetoothSettings(Activity activity) {
        try {
            Intent settings = new Intent(
                    Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(settings);
            activity.finish();
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Unable to open Bluetooth settings", unavailable);
        }
    }

    private int resource(String type, String name) {
        int id = app.getResources().getIdentifier(
                name, type, app.getPackageName());
        if (id == 0) {
            throw new IllegalStateException(
                    "Missing MyDevices resource " + type + "/" + name);
        }
        return id;
    }

    private Class<?> load(String name) throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) {
            throw new ClassNotFoundException(
                    "MyDevices class loader changed for " + name);
        }
        return type;
    }

    private static Method findDeclared(Class<?> type, String name)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name) || method.isSynthetic()) {
                continue;
            }
            if (found != null) {
                throw new NoSuchMethodException(
                        "Ambiguous MyDevices fragment method " + name);
            }
            found = method;
        }
        if (found == null) {
            throw new NoSuchMethodException(name);
        }
        return found;
    }

    private static Object invoke(
            Object receiver,
            String name,
            Class<?>[] parameters,
            Object... arguments) throws ReflectiveOperationException {
        return receiver.getClass().getMethod(name, parameters)
                .invoke(receiver, arguments);
    }

    private XposedInterface.HookBuilder hook(Method method, String id) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) {
            builder.setId(id);
        }
        return builder;
    }

    private static Object proxyObject(
            Object proxy, Method method, Object[] arguments) {
        switch (method.getName()) {
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return arguments != null
                        && arguments.length == 1
                        && proxy == arguments[0];
            case "toString":
                return "HealthPanelWatchPanel";
            default:
                return null;
        }
    }

    void releaseHooks() {
        for (XposedInterface.HookHandle handle : hooks) {
            try {
                handle.unhook();
            } catch (RuntimeException ignored) {}
        }
        hooks.clear();
        if (syncReceiver != null && app != null) {
            try {
                app.unregisterReceiver(syncReceiver);
            } catch (RuntimeException ignored) {}
        }
        syncReceiver = null;
    }

    private final class PanelSession {
        final Activity activity;
        final String deviceId;
        Object fragment;
        Object links;
        View body;
        View card;
        ImageView image;

        PanelSession(Activity activity, String deviceId) {
            this.activity = activity;
            this.deviceId = deviceId;
        }

        boolean valid() {
            return installed
                    && sessions.get(activity) == this
                    && !activity.isFinishing()
                    && !activity.isDestroyed();
        }
    }
}
