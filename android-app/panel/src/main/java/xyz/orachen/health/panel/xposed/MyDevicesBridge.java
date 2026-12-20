package xyz.orachen.health.panel.xposed;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import xyz.orachen.health.panel.WatchDeviceSpaceModel;

/**
 * Minimal Device Space bridge for ColorOS MyDevices 17.25.30.
 *
 * Every reflective symbol is checked before a hook is registered. The bridge projects only the
 * watch name, connection state, battery and charging state received from HP's own process.
 */
final class MyDevicesBridge {
    private static final String TAG = "HealthPanelMyDevices";
    private static final String CACHE = "healthpanel_mydevices_cache_v1";
    private static final String HOST_PACKAGE = "com.heytap.mydevices";
    private static final String DEVICE_APP_CONFIG_MANAGER =
            "com.heytap.mydevices.core.config.DeviceAppConfigManager";
    private static final String CONFIGURATION_MANAGER =
            "com.heytap.mydevices.core.config.ConfigurationManager";
    private static final String APP_AGENT_MANAGER =
            "com.heytap.mydevices.core.agent.AppAgentManager";
    private static final String DEVICE_APP_SCANNER =
            "com.heytap.mydevices.core.device.DeviceAppScannerImpl";
    private static final String DEVICE_APP =
            "com.oplus.mydevices.domain.entities.config.DeviceApp";
    private static final String DELETE_METHOD =
            "com.oplus.mydevices.domain.entities.config.DelDeviceMethod";
    private static final String DEVICE_APP_CONFIG =
            "com.oplus.mydevices.domain.entities.config.DeviceAppConfig";
    private static final String CARD_CONFIG =
            "com.oplus.mydevices.domain.entities.config.CardConfig";
    private static final String OBSERVER =
            "com.oplus.mydevices.domain.ports.scanner.IDeviceAppObserver";
    private static final String DEVICE_PORT =
            "com.oplus.mydevices.domain.ports.device.IDevice";
    private static final String DEVICE_ICON_CONVERTER =
            "com.heytap.mydevices.core.converter.product.DeviceIconConverter";
    private static final String DEVICE_INFO_KT =
            "com.oplus.mydevices.domain.entities.device.DeviceInfoKt";
    private static final String ICON_DIRECTORY = "device_image";
    private static final String ICON_FILE_PREFIX = "healthpanel_watch_icon_";
    private static final String ICON_URI_PREFIX =
            "content://com.oplus.mydevices.fileprovider/deviceIcon/";
    private static final int MAX_ICON_BYTES = 200 * 1024;
    private static final String NATIVE_PANEL_ACTION =
            "com.oplus.mydevices.ACTION_DEVICE_DETAILED_PANEL";

    private MyDevicesBridge() {}

    static Runnable install(
            XposedInterface module, ClassLoader loader, String ownerPackage)
            throws Throwable {
        Bridge bridge = new Bridge(module, loader, ownerPackage);
        try {
            bridge.install();
        } catch (Throwable failure) {
            bridge.close();
            throw failure;
        }
        Log.i(TAG, "MyDevices bridge ready");
        return bridge::close;
    }

    private static final class Bridge {
        private final XposedInterface module;
        private final ClassLoader loader;
        private final String ownerPackage;
        private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
        private final Object lock = new Object();

        private volatile Context app;
        private volatile boolean cardEnabled;
        private volatile WatchDeviceSpaceModel.Snapshot snapshot;
        private SharedPreferences cache;
        private HandlerThread workerThread;
        private Handler worker;
        private BroadcastReceiver syncReceiver;

        private Object virtualDeviceApp;
        private Object virtualDeviceAppConfig;
        private Field configMapField;
        private volatile Object capturedConfigManager;
        private volatile Object observer;
        private String announcedId;
        private volatile long lastProviderLogMs;
        private Method observerAdd;
        private Method observerUpdated;
        private Method observerRemoved;
        private volatile File iconFile;
        private volatile String iconHash = "";
        private volatile String iconDeviceId = "";
        private Method devicePackageMethod;
        private Method deviceIdMethod;

        Bridge(XposedInterface module, ClassLoader loader, String ownerPackage) {
            this.module = module;
            this.loader = loader;
            this.ownerPackage = ownerPackage;
        }

        void install() throws Throwable {
            Class<?> appManagerClass = load(DEVICE_APP_CONFIG_MANAGER);
            Class<?> configManagerClass = load(CONFIGURATION_MANAGER);
            Class<?> agentManagerClass = load(APP_AGENT_MANAGER);
            Class<?> deviceAppClass = load(DEVICE_APP);
            Class<?> deleteMethodClass = load(DELETE_METHOD);
            Class<?> appConfigClass = load(DEVICE_APP_CONFIG);
            Class<?> cardConfigClass = load(CARD_CONFIG);
            Class<?> observerClass = load(OBSERVER);

            Object deleteNone = Enum.valueOf(
                    deleteMethodClass.asSubclass(Enum.class), "NONE");
            Constructor<?> deviceAppConstructor = deviceAppClass.getDeclaredConstructor(
                    String.class, String.class, long.class, int.class,
                    boolean.class, boolean.class, Boolean.class, deleteMethodClass);
            deviceAppConstructor.setAccessible(true);
            virtualDeviceApp = deviceAppConstructor.newInstance(
                    "Health Panel", ownerPackage, 1L, 0,
                    false, false, Boolean.FALSE, deleteNone);

            Constructor<?> cardConstructor = cardConfigClass.getDeclaredConstructor(
                    String.class, long.class, int.class, int.class);
            cardConstructor.setAccessible(true);
            Object cardConfig = cardConstructor.newInstance(ownerPackage, 1L, 0, 1);
            Constructor<?> appConfigConstructor = appConfigClass.getDeclaredConstructor(
                    String.class, long.class, String.class, cardConfigClass,
                    int.class, String.class, String.class);
            appConfigConstructor.setAccessible(true);
            virtualDeviceAppConfig = appConfigConstructor.newInstance(
                    ownerPackage, 1L, "1.0", cardConfig, -1,
                    WatchDeviceSpaceModel.VIRTUAL_AUTHORITY,
                    WatchDeviceSpaceModel.VIRTUAL_TABLE);
            configMapField = uniqueMapField(configManagerClass);
            configMapField.setAccessible(true);

            Method packageName = deviceAppClass.getMethod("getPackageName");
            Method cacheList = uniqueCopyOnWriteListMethod(appManagerClass);
            Method isSupport = appManagerClass.getDeclaredMethod("isSupport", String.class);
            Method getDeviceApp =
                    appManagerClass.getDeclaredMethod("getDeviceApp", String.class);
            Method getConfigs = configManagerClass.getDeclaredMethod("getAppConfigurations");
            Method getConfigByPackage = configManagerClass.getDeclaredMethod(
                    "getOrParseCardXmlConfig", String.class);
            Method queryConfig = configManagerClass.getDeclaredMethod("queryAppConfig");

            observerAdd = observerClass.getMethod("onDeviceAdd", String.class);
            observerUpdated = observerClass.getMethod("onDeviceUpdated", String.class);
            observerRemoved = observerClass.getMethod(
                    "onDeviceRemoved", String.class, boolean.class, String.class);
            Method addObserver = agentManagerClass.getDeclaredMethod(
                    "addDeviceObserver", String.class, observerClass);
            Method removeObserver = agentManagerClass.getDeclaredMethod(
                    "removeDeviceObserver", String.class);

            Class<?> providerQueryClass = providerQueryClass();
            Log.i(TAG, "MyDevices provider query " + providerQueryClass.getName());
            Method queryAll = providerQueryClass.getDeclaredMethod(
                    "queryAllDevices", String.class);
            Method queryById = providerQueryClass.getDeclaredMethod(
                    "queryDeviceById", String.class, String.class);
            if (!List.class.isAssignableFrom(queryAll.getReturnType())
                    || queryById.getReturnType() != String.class) {
                throw new NoSuchMethodException("MyDevices provider query shape");
            }

            hook(cacheList, "hp.mydevices.support.cache", chain -> {
                Object result = chain.proceed();
                if (!isBridgeEnabled() || !(result instanceof CopyOnWriteArrayList)) {
                    return result;
                }
                CopyOnWriteArrayList<?> list = (CopyOnWriteArrayList<?>) result;
                for (Object item : list) {
                    if (ownerPackage.equals(invoke(packageName, item))) return result;
                }
                CopyOnWriteArrayList<Object> copy = new CopyOnWriteArrayList<>(list);
                copy.add(virtualDeviceApp);
                return copy;
            });
            hook(isSupport, "hp.mydevices.support.query", chain -> {
                if (isBridgeEnabled() && ownerPackage.equals(chain.getArg(0))) return true;
                return chain.proceed();
            });
            hook(getDeviceApp, "hp.mydevices.device.app", chain -> {
                if (isBridgeEnabled() && ownerPackage.equals(chain.getArg(0))) {
                    return virtualDeviceApp;
                }
                return chain.proceed();
            });

            Method configPackageName = appConfigClass.getMethod("getPackageName");
            hook(getConfigs, "hp.mydevices.config.list", chain -> {
                Object manager = chain.getThisObject();
                capturedConfigManager = manager;
                if (isBridgeEnabled()) putConfig(manager, true);
                Object result = chain.proceed();
                if (!isBridgeEnabled() || !(result instanceof List)) return result;
                List<?> list = (List<?>) result;
                for (Object item : list) {
                    if (ownerPackage.equals(invoke(configPackageName, item))) return result;
                }
                ArrayList<Object> copy = new ArrayList<>(list);
                copy.add(virtualDeviceAppConfig);
                return copy;
            });
            hook(getConfigByPackage, "hp.mydevices.config.package", chain -> {
                capturedConfigManager = chain.getThisObject();
                if (isBridgeEnabled() && ownerPackage.equals(chain.getArg(0))) {
                    return virtualDeviceAppConfig;
                }
                return chain.proceed();
            });
            hook(queryConfig, "hp.mydevices.config.refresh", chain -> {
                Object manager = chain.getThisObject();
                capturedConfigManager = manager;
                Object result = chain.proceed();
                if (isBridgeEnabled()) putConfig(manager, true);
                return result;
            });

            hook(addObserver, "hp.mydevices.observer.add", chain -> {
                Object result = chain.proceed();
                if (ownerPackage.equals(chain.getArg(0))
                        && chain.getArg(1) != null
                        && observerClass.isInstance(chain.getArg(1))) {
                    synchronized (lock) {
                        observer = chain.getArg(1);
                        announcedId = null;
                    }
                    scheduleObserverPublish();
                }
                return result;
            });
            hook(removeObserver, "hp.mydevices.observer.remove", chain -> {
                if (ownerPackage.equals(chain.getArg(0))) {
                    synchronized (lock) {
                        observer = null;
                        announcedId = null;
                    }
                }
                return chain.proceed();
            });

            hook(queryAll, "hp.mydevices.provider.all", chain -> {
                if (!isVirtualUri(chain.getArg(0))) return chain.proceed();
                if (!isCardEnabled()) return Collections.emptyList();
                String json = currentJson();
                if (!json.isEmpty()) logProviderServed(json);
                return json.isEmpty() ? Collections.emptyList()
                        : Collections.singletonList(json);
            });
            hook(queryById, "hp.mydevices.provider.by-id", chain -> {
                if (!isVirtualUri(chain.getArg(0))) return chain.proceed();
                if (!isCardEnabled()) return "";
                WatchDeviceSpaceModel.Snapshot current = snapshot;
                if (current == null
                        || !current.valid()
                        || !current.deviceId().equals(chain.getArg(1))) return "";
                String json = currentJson();
                if (!json.isEmpty()) logProviderServed(json);
                return json;
            });

            try {
                installControlCenterRoute();
            } catch (Throwable unavailable) {
                Log.w(TAG, "MyDevices control-center click hook unavailable", unavailable);
            }
            try {
                installIconHooks();
            } catch (Throwable unavailable) {
                Log.w(TAG, "MyDevices icon hook unavailable", unavailable);
            }

            Class<?> applicationClass =
                    Class.forName("android.app.Application", false, loader);
            Method onCreate = applicationClass.getDeclaredMethod("onCreate");
            hook(onCreate, "hp.mydevices.application", chain -> {
                Object result = chain.proceed();
                Object instance = chain.getThisObject();
                if (instance instanceof Application
                        && instance.getClass().getClassLoader() == loader) {
                    attach((Application) instance);
                }
                return result;
            });
        }

        private void installControlCenterRoute() throws ReflectiveOperationException {
            Class<?> devicePort = load(DEVICE_PORT);
            forceDeviceIdentity(devicePort);
            Class<?> producer = load("aa.Bg");
            Class<?> eventClass = load(
                    "com.oplus.mydevices.domain.entities.plugin.ClickEvent");
            ControlCenterEvents events = new ControlCenterEvents(eventClass);
            Method build = producer.getDeclaredMethod(
                    "buildDetailPanelClickEvent", devicePort);
            if (build.getDeclaringClass().getClassLoader() != loader
                    || !List.class.isAssignableFrom(build.getReturnType())
                    || Modifier.isStatic(build.getModifiers())) {
                throw new NoSuchMethodException(
                        "MyDevices control-center click contract changed");
            }
            hook(build, "hp.mydevices.control-center.route", chain -> {
                Object result = chain.proceed();
                if (!isCardEnabled()
                        || !isOwnVirtualDevice(chain.getArg(0))
                        || !(result instanceof List)) {
                    return result;
                }
                List<?> redirected = events.redirect(
                        (List<?>) result,
                        ownerPackage,
                        HOST_PACKAGE,
                        NATIVE_PANEL_ACTION);
                if (redirected != result) {
                    Log.i(TAG, "MyDevices control-center native panel routed");
                    return redirected;
                }
                return result;
            });
            Log.i(TAG, "MyDevices control-center click hook ready");
        }

        private void installIconHooks() throws ReflectiveOperationException {
            Class<?> devicePort = load(DEVICE_PORT);
            forceDeviceIdentity(devicePort);
            Class<?> converter = load(DEVICE_ICON_CONVERTER);
            Method file = converter.getDeclaredMethod(
                    "getIconFileByRawUri", devicePort);
            Method uri = converter.getDeclaredMethod(
                    "convertIconUri", devicePort);
            if (file.getDeclaringClass().getClassLoader() != loader
                    || uri.getDeclaringClass().getClassLoader() != loader
                    || file.getReturnType() != File.class
                    || uri.getReturnType() != String.class) {
                throw new NoSuchMethodException("MyDevices icon contract changed");
            }
            hook(file, "hp.mydevices.icon.file", chain -> {
                File icon = iconForDevice(chain.getArg(0));
                return icon != null ? icon : chain.proceed();
            });
            hook(uri, "hp.mydevices.icon.uri", chain -> {
                File icon = iconForDevice(chain.getArg(0));
                return icon != null ? contentUri(icon) : chain.proceed();
            });
            try {
                Method lookup = load(DEVICE_INFO_KT).getDeclaredMethod(
                        "getPluginLookupPackage", devicePort);
                if (Modifier.isStatic(lookup.getModifiers())
                        && lookup.getReturnType() == String.class) {
                    hook(lookup, "hp.mydevices.icon.plugin", chain -> {
                        if (isCardEnabled() && isOwnVirtualDevice(chain.getArg(0))) {
                            return HOST_PACKAGE;
                        }
                        return chain.proceed();
                    });
                }
            } catch (Throwable unavailable) {
                Log.w(TAG, "MyDevices icon lookup hook unavailable", unavailable);
            }
            Log.i(TAG, "MyDevices icon hooks ready");
        }

        private void forceDeviceIdentity(Class<?> devicePort)
                throws NoSuchMethodException {
            if (devicePackageMethod == null) {
                Method pkg = devicePort.getMethod("getDeviceAppPackage");
                if (pkg.getReturnType() != String.class) {
                    throw new NoSuchMethodException("MyDevices DeviceApp package shape");
                }
                devicePackageMethod = pkg;
            }
            if (deviceIdMethod == null) {
                Method id = devicePort.getMethod("getMyDeviceId");
                if (id.getReturnType() != String.class) {
                    throw new NoSuchMethodException("MyDevices device-id shape");
                }
                deviceIdMethod = id;
            }
        }

        private boolean isOwnVirtualDevice(Object device) {
            if (device == null || devicePackageMethod == null) return false;
            try {
                Object pkg = devicePackageMethod.invoke(device);
                Object id = deviceIdMethod == null ? null : deviceIdMethod.invoke(device);
                return ownerPackage.equals(pkg)
                        && id instanceof String
                        && ((String) id).startsWith(WatchDeviceSpaceModel.DEVICE_ID_PREFIX);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return false;
            }
        }

        private File iconForDevice(Object device) {
            File current = iconFile;
            WatchDeviceSpaceModel.Snapshot snap = snapshot;
            return isCardEnabled()
                    && current != null
                    && current.isFile()
                    && snap != null
                    && snap.deviceId().equals(iconDeviceId)
                    && isOwnVirtualDevice(device)
                    ? current : null;
        }

        private static String contentUri(File icon) {
            return ICON_URI_PREFIX + icon.getName();
        }

        private void attach(Application application) {
            if (app != null) return;
            synchronized (lock) {
                if (app != null) return;
                app = application.getApplicationContext();
                cache = app.getSharedPreferences(CACHE, Context.MODE_PRIVATE);
                loadCache();
                loadIconCache();
                if (capturedConfigManager != null) putConfig(capturedConfigManager, true);
                workerThread = new HandlerThread("HealthPanel-MyDevices");
                workerThread.start();
                worker = new Handler(workerThread.getLooper());
                syncReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        receive(intent, this);
                    }
                };
                try {
                    IntentFilter filter = new IntentFilter(action());
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        app.registerReceiver(
                                syncReceiver, filter, Context.RECEIVER_EXPORTED);
                    } else {
                        app.registerReceiver(syncReceiver, filter);
                    }
                    Log.i(TAG, "MyDevices bridge attached");
                    requestPull();
                } catch (RuntimeException failure) {
                    Log.w(TAG, "Unable to attach MyDevices receiver", failure);
                }
            }
            scheduleObserverPublish();
        }

        private void receive(Intent intent, BroadcastReceiver receiver) {
            if (!trustedSender(receiver)) return;
            boolean nextEnabled = intent.getBooleanExtra(
                    WatchDeviceSpaceModel.EXTRA_ENABLED, true);
            WatchDeviceSpaceModel.Snapshot next = null;
            byte[] nextIcon = null;
            String nextIconHash = null;
            if (nextEnabled) {
                String id = intent.getStringExtra(WatchDeviceSpaceModel.EXTRA_DEVICE_ID);
                String name = WatchDeviceSpaceModel.sanitizeDisplayName(
                        intent.getStringExtra(WatchDeviceSpaceModel.EXTRA_WATCH_NAME));
                int battery = intent.getIntExtra(
                        WatchDeviceSpaceModel.EXTRA_BATTERY, -1);
                battery = Math.max(-1, Math.min(100, battery));
                next = new WatchDeviceSpaceModel.Snapshot(
                        id,
                        name,
                        intent.getBooleanExtra(
                                WatchDeviceSpaceModel.EXTRA_CONNECTED, false),
                        battery,
                        intent.getBooleanExtra(
                                WatchDeviceSpaceModel.EXTRA_CHARGING, false),
                        Math.max(0L, intent.getLongExtra(
                                WatchDeviceSpaceModel.EXTRA_UPDATED_AT, 0L)));
                if (!next.valid()) return;
                nextIcon = intent.getByteArrayExtra(
                        WatchDeviceSpaceModel.EXTRA_ICON_BYTES);
                nextIconHash = intent.getStringExtra(
                        WatchDeviceSpaceModel.EXTRA_ICON_HASH);
            }
            synchronized (lock) {
                cardEnabled = nextEnabled;
                snapshot = next;
                if (nextEnabled && validIconPayload(nextIcon, nextIconHash)) {
                    persistIconLocked(next.deviceId(), nextIcon, nextIconHash);
                }
                saveCache();
                Log.i(
                        TAG,
                        nextEnabled
                                ? "MyDevices snapshot updated"
                                : "MyDevices card disabled");
            }
            if (capturedConfigManager != null) putConfig(capturedConfigManager, true);
            scheduleObserverPublish();
        }

        private boolean trustedSender(BroadcastReceiver receiver) {
            if (app == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return false;
            }
            try {
                int uid = receiver.getSentFromUid();
                if (uid < 0) return false;
                String[] packages = app.getPackageManager().getPackagesForUid(uid);
                if (packages != null) {
                    for (String packageName : packages) {
                        if (ownerPackage.equals(packageName)) return true;
                    }
                }
            } catch (RuntimeException | LinkageError ignored) {}
            return false;
        }

        private boolean isBridgeEnabled() {
            // The explicitly selected LSPosed scope is the opt-in. Keep the virtual provider
            // registered even when no card is active so the host captures its observer early.
            return true;
        }

        private boolean isCardEnabled() {
            WatchDeviceSpaceModel.Snapshot current = snapshot;
            return cardEnabled && current != null && current.valid();
        }

        private String currentJson() {
            WatchDeviceSpaceModel.Snapshot current = snapshot;
            if (!cardEnabled || current == null || !current.valid()) return "";
            File currentIcon = iconFile;
            String iconUri = currentIcon != null
                    && currentIcon.isFile()
                    && current.deviceId().equals(iconDeviceId)
                    ? contentUri(currentIcon) : null;
            return WatchDeviceSpaceModel.toDeviceDataJson(
                    current, ownerPackage, iconUri);
        }

        private void logProviderServed(String json) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastProviderLogMs >= 5_000L) {
                lastProviderLogMs = now;
                Log.i(TAG, "MyDevices provider served bytes=" + json.length());
            }
        }

        private void scheduleObserverPublish() {
            Handler handler = worker;
            if (handler != null) {
                handler.removeCallbacks(this::publishObserver);
                handler.post(this::publishObserver);
            }
        }

        private void publishObserver() {
            synchronized (lock) {
                Object currentObserver = observer;
                if (currentObserver == null) return;
                WatchDeviceSpaceModel.Snapshot current = snapshot;
                String nextId = isCardEnabled() ? current.deviceId() : null;
                try {
                    if (announcedId != null && !announcedId.equals(nextId)) {
                        observerRemoved.invoke(
                                currentObserver, announcedId, false, ownerPackage);
                        announcedId = null;
                    }
                    if (nextId == null) return;
                    if (announcedId == null) {
                        observerAdd.invoke(currentObserver, nextId);
                        announcedId = nextId;
                    } else {
                        observerUpdated.invoke(currentObserver, nextId);
                    }
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    Log.w(TAG, "Unable to publish MyDevices observer state", failure);
                }
            }
        }

        @SuppressWarnings("unchecked")
        private void putConfig(Object manager, boolean present) {
            if (manager == null || configMapField == null) return;
            try {
                Object raw = configMapField.get(manager);
                if (raw instanceof Map) {
                    Map<Object, Object> values = (Map<Object, Object>) raw;
                    if (present) values.put(ownerPackage, virtualDeviceAppConfig);
                    else values.remove(ownerPackage);
                }
            } catch (IllegalAccessException | RuntimeException failure) {
                Log.w(TAG, "Unable to update MyDevices configuration", failure);
            }
        }

        private void loadCache() {
            cardEnabled = cache.getBoolean("enabled", false);
            String id = cache.getString("deviceId", "");
            String name = cache.getString("watchName", "");
            WatchDeviceSpaceModel.Snapshot stored = new WatchDeviceSpaceModel.Snapshot(
                    id,
                    name,
                    cache.getBoolean("connected", false),
                    cache.getInt("battery", -1),
                    cache.getBoolean("charging", false),
                    cache.getLong("updatedAt", 0L));
            snapshot = stored.valid() ? stored : null;
        }

        private void saveCache() {
            if (cache == null) return;
            SharedPreferences.Editor editor = cache.edit().putBoolean("enabled", cardEnabled);
            WatchDeviceSpaceModel.Snapshot current = snapshot;
            if (current == null) {
                editor.remove("deviceId").remove("watchName").remove("connected")
                        .remove("battery").remove("charging").remove("updatedAt");
            } else {
                editor.putString("deviceId", current.deviceId())
                        .putString("watchName", current.watchName())
                        .putBoolean("connected", current.connected())
                        .putInt("battery", current.batteryPercent())
                        .putBoolean("charging", current.charging())
                        .putLong("updatedAt", current.updatedAtMs());
            }
            editor.apply();
        }

        private void loadIconCache() {
            if (cache == null) return;
            String storedDevice = cache.getString("iconDeviceId", "");
            String storedHash = cache.getString("iconHash", "");
            String storedName = cache.getString("iconFileName", "");
            if (!storedDevice.startsWith(WatchDeviceSpaceModel.DEVICE_ID_PREFIX)
                    || !validIconHash(storedHash)
                    || !storedName.equals(iconFileName(storedDevice, storedHash))) {
                return;
            }
            File directory = iconDirectory();
            File stored = directory == null ? null : new File(directory, storedName);
            if (stored != null && stored.isFile()
                    && stored.length() > 12 && stored.length() <= MAX_ICON_BYTES) {
                iconFile = stored;
                iconDeviceId = storedDevice;
                iconHash = storedHash;
            }
        }

        private void persistIconLocked(
                String deviceId, byte[] bytes, String hash) {
            if (!validIconHash(hash) || !deviceId.startsWith(
                    WatchDeviceSpaceModel.DEVICE_ID_PREFIX)) return;
            String name = iconFileName(deviceId, hash);
            File existing = iconFile;
            if (existing != null
                    && existing.isFile()
                    && name.equals(existing.getName())
                    && deviceId.equals(iconDeviceId)
                    && hash.equals(iconHash)
                    && existing.length() == bytes.length) {
                return;
            }
            File directory = iconDirectory();
            if (directory == null) return;
            File target = new File(directory, name);
            File temporary = new File(
                    directory, ICON_FILE_PREFIX + "pending.tmp");
            try {
                try (FileOutputStream output = new FileOutputStream(temporary)) {
                    output.write(bytes);
                    output.getFD().sync();
                }
                try {
                    Files.move(
                            temporary.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(
                            temporary.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                File[] old = directory.listFiles();
                if (old != null) {
                    for (File file : old) {
                        if (file.isFile()
                                && file.getName().startsWith(ICON_FILE_PREFIX)
                                && !file.getName().equals(name)) {
                            file.delete();
                        }
                    }
                }
                iconFile = target;
                iconDeviceId = deviceId;
                iconHash = hash;
                if (cache != null) {
                    cache.edit()
                            .putString("iconDeviceId", deviceId)
                            .putString("iconHash", hash)
                            .putString("iconFileName", name)
                            .apply();
                }
                Log.i(TAG, "MyDevices device image updated");
            } catch (Exception unavailable) {
                temporary.delete();
                Log.w(TAG, "Unable to persist MyDevices device image", unavailable);
            }
        }

        private File iconDirectory() {
            Context context = app;
            if (context == null) return null;
            File base = context.getCacheDir();
            if (base == null) return null;
            File directory = new File(base, ICON_DIRECTORY);
            if (!directory.isDirectory() && !directory.mkdirs()) return null;
            return directory;
        }

        private static boolean validIconPayload(byte[] bytes, String hash) {
            if (bytes == null
                    || bytes.length <= 12
                    || bytes.length > MAX_ICON_BYTES
                    || !validIconHash(hash)) {
                return false;
            }
            return bytes[0] == 'R' && bytes[1] == 'I'
                    && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E'
                    && bytes[10] == 'B' && bytes[11] == 'P';
        }

        private static boolean validIconHash(String hash) {
            return hash != null && hash.matches("[0-9a-f]{64}");
        }

        private static String iconFileName(String deviceId, String hash) {
            return ICON_FILE_PREFIX
                    + Integer.toHexString(deviceId.hashCode())
                    + "_"
                    + hash.substring(0, 20)
                    + ".webp";
        }

        private boolean isVirtualUri(Object raw) {
            return raw != null
                    && WatchDeviceSpaceModel.VIRTUAL_URI.equals(raw.toString());
        }

        private String action() {
            return ownerPackage + WatchDeviceSpaceModel.BROADCAST_SUFFIX;
        }

        private void requestPull() {
            Context context = app;
            if (context == null) return;
            try {
                Intent intent = new Intent(ownerPackage + WatchDeviceSpaceModel.PULL_SUFFIX)
                        .setPackage(ownerPackage);
                if (Build.VERSION.SDK_INT >= 34) {
                    context.sendBroadcast(
                            intent,
                            null,
                            android.app.BroadcastOptions.makeBasic()
                                    .setShareIdentityEnabled(true).toBundle());
                } else {
                    context.sendBroadcast(intent);
                }
            } catch (RuntimeException ignored) {}
        }

        private void hook(Method method, String id, XposedInterface.Hooker hooker) {
            XposedInterface.HookBuilder builder = module.hook(method);
            if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
            handles.add(builder.intercept(hooker));
        }

        private Class<?> providerQueryClass() throws ReflectiveOperationException {
            Class<?> scanner = load(DEVICE_APP_SCANNER);
            Class<?> found = null;
            for (Method method : scanner.getDeclaredMethods()) {
                Class<?> returnType = method.getReturnType();
                if (returnType.isPrimitive()
                        || returnType == Object.class
                        || returnType.getName().startsWith("java.")
                        || returnType.getClassLoader() != loader) continue;
                try {
                    Method all = returnType.getDeclaredMethod(
                            "queryAllDevices", String.class);
                    Method byId = returnType.getDeclaredMethod(
                            "queryDeviceById", String.class, String.class);
                    if (!Modifier.isAbstract(all.getModifiers())
                            && !Modifier.isAbstract(byId.getModifiers())
                            && List.class.isAssignableFrom(all.getReturnType())
                            && byId.getReturnType() == String.class) {
                        if (found != null && found != returnType) {
                            throw new NoSuchMethodException(
                                    "Ambiguous MyDevices provider query class");
                        }
                        found = returnType;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
            if (found == null) {
                throw new NoSuchMethodException("MyDevices provider query class");
            }
            return found;
        }

        private Class<?> load(String name) throws ClassNotFoundException {
            return Class.forName(name, false, loader);
        }

        private void close() {
            synchronized (handles) {
                for (XposedInterface.HookHandle handle : handles) {
                    try {
                        handle.unhook();
                    } catch (RuntimeException ignored) {}
                }
                handles.clear();
            }
            if (app != null && syncReceiver != null) {
                try {
                    app.unregisterReceiver(syncReceiver);
                } catch (RuntimeException ignored) {}
            }
            if (workerThread != null) workerThread.quitSafely();
        }
    }

    /**
     * Rewrites only this module's activity destination in ColorOS control-center events.
     * The OEM provider event and all unrelated devices remain untouched.
     */
    private static final class ControlCenterEvents {
        private final Method type;
        private final Method packageName;
        private final Method action;
        private final Method flags;
        private final Method dataUri;
        private final Method uri;
        private final Method methodName;
        private final Method params;
        private final Method copy;

        ControlCenterEvents(Class<?> eventClass) throws ReflectiveOperationException {
            type = eventClass.getMethod("getType");
            packageName = eventClass.getMethod("getPackageName");
            action = eventClass.getMethod("getAction");
            flags = eventClass.getMethod("getFlags");
            dataUri = eventClass.getMethod("getDataUri");
            uri = eventClass.getMethod("getUri");
            methodName = eventClass.getMethod("getMethod");
            params = eventClass.getMethod("getParams");
            copy = eventClass.getMethod(
                    "copy",
                    String.class,
                    String.class,
                    String.class,
                    int.class,
                    String.class,
                    String.class,
                    String.class,
                    List.class);
            if (type.getReturnType() != String.class
                    || packageName.getReturnType() != String.class
                    || action.getReturnType() != String.class
                    || flags.getReturnType() != int.class
                    || !List.class.isAssignableFrom(params.getReturnType())
                    || copy.getReturnType() != eventClass) {
                throw new NoSuchMethodException(
                        "MyDevices ClickEvent contract changed");
            }
        }

        List<?> redirect(
                List<?> events,
                String ownerPackage,
                String targetPackage,
                String targetAction)
                throws ReflectiveOperationException {
            ArrayList<Object> replaced = new ArrayList<>(events.size());
            boolean changed = false;
            for (Object event : events) {
                if (event != null
                        && "activity".equals(type.invoke(event))
                        && ownerPackage.equals(packageName.invoke(event))
                        && !targetAction.equals(action.invoke(event))) {
                    replaced.add(copy.invoke(
                            event,
                            "activity",
                            targetPackage,
                            targetAction,
                            flags.invoke(event),
                            dataUri.invoke(event),
                            uri.invoke(event),
                            methodName.invoke(event),
                            params.invoke(event)));
                    changed = true;
                } else {
                    replaced.add(event);
                }
            }
            return changed ? replaced : events;
        }
    }

    private static Method uniqueCopyOnWriteListMethod(Class<?> type)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            int flags = method.getModifiers();
            if (Modifier.isStatic(flags)
                    || method.isSynthetic()
                    || method.getParameterCount() != 0
                    || !CopyOnWriteArrayList.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            if (found != null) {
                throw new NoSuchMethodException("Ambiguous MyDevices app list method");
            }
            found = method;
        }
        if (found == null) {
            throw new NoSuchMethodException("MyDevices app list method");
        }
        return found;
    }

    private static Field uniqueMapField(Class<?> type) throws NoSuchFieldException {
        Field found = null;
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || !Map.class.isAssignableFrom(field.getType())) continue;
            if (found != null) {
                throw new NoSuchFieldException("Ambiguous MyDevices config map field");
            }
            found = field;
        }
        if (found == null) throw new NoSuchFieldException("MyDevices config map field");
        return found;
    }

    private static Object invoke(Method method, Object receiver) {
        try {
            return method.invoke(receiver);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }
}
