package xyz.orachen.health.panel.xposed;

import android.content.pm.ApplicationInfo;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam;
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;
import io.github.libxposed.api.XposedInterface;
import java.util.ArrayList;
import java.util.List;

/**
 * Optional LSPosed entry point for ColorOS features that publish no public callback.
 *
 * Clock and Calendar expose no public ringing callback. Their adapters validate the active host
 * contract before hooking. ColorOS Device Space projects only HP's watch state.
 */
public final class HealthPanelModule extends XposedModule {
    private static final String TAG = "HealthPanelLSPosed";
    private static final String UMS_PACKAGE = "com.oplus.pantanal.ums";
    private static final String MYDEVICES_PACKAGE = "com.heytap.mydevices";
    private static final String MYDEVICES_CARDS_PROCESS = "com.heytap.mydevices:cards";
    private static final String CALENDAR_PACKAGE = "com.coloros.calendar";
    private static final String CLOCK_PACKAGE = "com.coloros.alarmclock";

    private volatile String processName;
    private volatile String targetPackageName;
    private volatile String targetProcessName;
    private volatile String targetOwnerPackage;
    private volatile ClassLoader targetClassLoader;
    private volatile Runnable targetCleanup;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        ApplicationInfo owner = getModuleApplicationInfo();
        if (owner == null || !validOwner(owner.packageName)) {
            Log.w(TAG, "Rejected unexpected module owner");
            return;
        }
        installTarget(
                param.getPackageName(),
                processName,
                param.getClassLoader(),
                owner.packageName,
                false);
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        String packageName = targetPackageName;
        String process = targetProcessName;
        String owner = targetOwnerPackage;
        ClassLoader loader = targetClassLoader;
        if (!managedPackage(packageName) || process == null || loader == null ||
                !validOwner(owner)) {
            Log.w(TAG, "Unable to save state for hot reload");
            return false;
        }

        Runnable cleanup = targetCleanup;
        targetCleanup = null;
        if (cleanup != null) {
            try {
                cleanup.run();
            } catch (Throwable error) {
                Log.w(TAG, "Unable to release hooks before hot reload", error);
            }
        }

        // Only JDK and Android types cross module ClassLoader boundaries.
        param.setSavedInstanceState(new Object[]{packageName, process, owner, loader});
        Log.i(TAG, "Accepted hot reload for " + packageName + " / " + process);
        return true;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        List<XposedInterface.HookHandle> oldHandles = param.getOldHookHandles();
        if (oldHandles != null) {
            for (XposedInterface.HookHandle handle : oldHandles) {
                try {
                    handle.unhook();
                } catch (RuntimeException ignored) {}
            }
        }

        processName = param.getProcessName();
        Object raw = param.getSavedInstanceState();
        if (!(raw instanceof Object[])) {
            Log.w(TAG, "Hot reload state unavailable");
            return;
        }
        Object[] saved = (Object[]) raw;
        if (saved.length < 4 ||
                !(saved[0] instanceof String) ||
                !(saved[1] instanceof String) ||
                !(saved[2] instanceof String) ||
                !(saved[3] instanceof ClassLoader)) {
            Log.w(TAG, "Hot reload state has an unexpected shape");
            return;
        }
        String packageName = (String) saved[0];
        String process = (String) saved[1];
        String owner = (String) saved[2];
        ClassLoader loader = (ClassLoader) saved[3];
        if (!managedPackage(packageName) || !validOwner(owner)) {
            Log.w(TAG, "Rejected unexpected hot reload target");
            return;
        }
        installTarget(packageName, process, loader, owner, true);
        Log.i(TAG, "Hot reload hooks installed for " + packageName + " / " + process);
    }

    private void installTarget(
            String packageName,
            String process,
            ClassLoader loader,
            String ownerPackage,
            boolean hotReload) {
        if (!managedPackage(packageName) || process == null || loader == null ||
                !validOwner(ownerPackage)) {
            Log.i(TAG, "Skipped unrelated LSPosed target " + packageName + " / " + process);
            return;
        }

        List<Runnable> cleanups = new ArrayList<>();
        targetPackageName = packageName;
        targetProcessName = process;
        targetOwnerPackage = ownerPackage;
        targetClassLoader = loader;

        if (UMS_PACKAGE.equals(packageName) && UMS_PACKAGE.equals(process)) {
            try {
                cleanups.add(UmsFluidHook.install(this, loader, ownerPackage));
            } catch (Throwable unavailable) {
                Log.w(TAG, "UMS fluid hook unavailable", unavailable);
            }
        } else if (MYDEVICES_PACKAGE.equals(packageName)) {
            if (MYDEVICES_PACKAGE.equals(process)) {
                try {
                    cleanups.add(MyDevicesBridge.install(this, loader, ownerPackage));
                } catch (Throwable unavailable) {
                    Log.w(TAG, "MyDevices hook unavailable", unavailable);
                }
            } else if (MYDEVICES_CARDS_PROCESS.equals(process)) {
                try {
                    cleanups.add(MyDevicesCardsHook.install(this, loader, ownerPackage));
                } catch (Throwable unavailable) {
                    Log.w(TAG, "MyDevices card tap hook unavailable", unavailable);
                }
            }
        } else if (CALENDAR_PACKAGE.equals(packageName) &&
                CALENDAR_PACKAGE.equals(process)) {
            try {
                cleanups.add(CalendarForceAlertHook.install(this, loader, ownerPackage));
            } catch (Throwable unavailable) {
                Log.w(TAG, "Calendar force-alert hook unavailable", unavailable);
            }
        } else if (CLOCK_PACKAGE.equals(packageName) && CLOCK_PACKAGE.equals(process)) {
            try {
                cleanups.add(ClockAlarmHook.install(this, loader, ownerPackage));
            } catch (Throwable unavailable) {
                // Protective mode keeps the host intact; diagnostics remain explicit.
                Log.w(TAG, "Clock alarm hook unavailable", unavailable);
            }
            try {
                cleanups.add(ClockTimerHook.install(this, loader, ownerPackage));
            } catch (Throwable unavailable) {
                Log.w(TAG, "Clock timer hook unavailable", unavailable);
            }
        }

        targetCleanup = cleanups.isEmpty() ? null : combineCleanups(cleanups);
        Log.i(
                TAG,
                (hotReload ? "Reinstalled" : "Installed") +
                        " hooks for " + packageName + " / " + process +
                        " components=" + cleanups.size());
    }

    private static Runnable combineCleanups(List<Runnable> cleanups) {
        return () -> {
            for (int index = cleanups.size() - 1; index >= 0; index--) {
                try {
                    cleanups.get(index).run();
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to release one LSPosed hook group", error);
                }
            }
        };
    }

    private static boolean managedPackage(String packageName) {
        return UMS_PACKAGE.equals(packageName) ||
                MYDEVICES_PACKAGE.equals(packageName) ||
                CALENDAR_PACKAGE.equals(packageName) ||
                CLOCK_PACKAGE.equals(packageName);
    }

    private static boolean validOwner(String packageName) {
        return packageName != null &&
                packageName.startsWith("xyz.orachen.health.panel");
    }
}
