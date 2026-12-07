package io.github.yusukeiwaki.rakuminimimamori

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.UserManager
import android.provider.Settings
import android.util.Log

enum class Mode { NONE, KIOSK, MAINTENANCE }

/**
 * 端末の状態を変えるのはこの2関数だけにする (設計書 9章)。
 * local flavor では、エミュレータでの開発を止めないため adb とインストール系の制限を外す。
 * 本番との差分は LOCAL_SKIPPED に集約してある。
 */
object PolicyManager {
    private const val TAG = "MimamoriPolicy"

    private val KIOSK_RESTRICTIONS = listOf(
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_USER_SWITCH,
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        UserManager.DISALLOW_UNINSTALL_APPS,
        UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
        UserManager.DISALLOW_USB_FILE_TRANSFER,
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_AIRPLANE_MODE,
        UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS,
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_CONFIG_LOCATION,
        UserManager.DISALLOW_CREATE_WINDOWS,
        UserManager.DISALLOW_SYSTEM_ERROR_DIALOGS,
        UserManager.DISALLOW_MODIFY_ACCOUNTS,
    )

    private val LOCAL_SKIPPED = setOf(
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        UserManager.DISALLOW_UNINSTALL_APPS,
        UserManager.DISALLOW_USB_FILE_TRANSFER,
    )

    private val HIDE_CANDIDATES = listOf(
        "com.android.chrome",
        "com.google.android.apps.photos",
        "com.google.android.youtube",
        "com.google.android.gm",
    )

    private val RAKUTEN_OPTIONAL_APPS = setOf(
        "com.rakuten.feed",
        "jp.co.rakuten_bank.rakutenbank",
        "jp.co.rakuten.music",
        "jp.co.rakuten.kc.rakutencardapp.android",
        "jp.co.rakuten.android",
        "jp.co.rakuten.mobile.browser",
        "jp.co.rakuten.travel.andro",
        "jp.co.rakuten.video.showtimeplayer",
        "jp.co.rakuten.pay",
    )

    fun adminComponent(ctx: Context) = ComponentName(ctx, AdminReceiver::class.java)

    fun isDeviceOwner(ctx: Context): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isDeviceOwnerApp(ctx.packageName)
    }

    /** Android 9 checks DISALLOW_INSTALL_APPS even for Device Owner sessions. */
    @Synchronized
    fun withSelfUpdateSession(ctx: Context, createSession: () -> Int): Int {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val admin = adminComponent(ctx)
        val restriction = UserManager.DISALLOW_INSTALL_APPS
        if (!dpm.getUserRestrictions(admin).getBoolean(restriction)) return createSession()
        dpm.clearUserRestriction(admin, restriction)
        try {
            return createSession()
        } finally {
            dpm.addUserRestriction(admin, restriction)
        }
    }

    @Synchronized
    fun restoreInstallRestriction(ctx: Context) {
        if (!BuildConfig.LOCAL_DEV && isDeviceOwner(ctx) && MimamoriApp.sessionOf(ctx).mode() == Mode.KIOSK) {
            ctx.getSystemService(DevicePolicyManager::class.java)
                .addUserRestriction(adminComponent(ctx), UserManager.DISALLOW_INSTALL_APPS)
        }
    }

    @Synchronized
    fun enterKiosk(ctx: Context) {
        MimamoriApp.sessionOf(ctx).setMode(Mode.KIOSK)
        if (!isDeviceOwner(ctx)) {
            Log.w(TAG, "not device owner; kiosk policy not applied (UI only)")
            openKiosk(ctx)
            return
        }
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val admin = adminComponent(ctx)
        val pkg = ctx.packageName
        val keepAdb = BuildConfig.LOCAL_DEV || BuildConfig.KEEP_ADB_IN_KIOSK
        if (keepAdb) {
            runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES) }
        }
        KIOSK_RESTRICTIONS
            .filterNot { (BuildConfig.LOCAL_DEV && it in LOCAL_SKIPPED) ||
                (keepAdb && it == UserManager.DISALLOW_DEBUGGING_FEATURES) }
            .forEach { runCatching { dpm.addUserRestriction(admin, it) } }
        runCatching {
            dpm.setLockTaskPackages(admin, arrayOf(pkg))
            // 電源メニューも出さない (GLOBAL_ACTIONS を含めない)
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            dpm.setStatusBarDisabled(admin, true)
            dpm.setKeyguardDisabled(admin, true)
            if (!keepAdb) dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "0")
            dpm.setUninstallBlocked(admin, pkg, true)
            dpm.setPermittedAccessibilityServices(admin, emptyList())
        }
        listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ).forEach { perm ->
            runCatching {
                dpm.setPermissionGrantState(admin, pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
        }
        // 位置情報を ON・高精度に固定 (WRITE_SECURE_SETTINGS を adb で付与済みであること)
        runCatching {
            @Suppress("DEPRECATION")
            Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_HIGH_ACCURACY)
        }
        runCatching {
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, home, ComponentName(ctx, KioskActivity::class.java))
        }
        hideUnneededApps(ctx, dpm, admin, hide = true)
        ensureBatterySaverSuppressed(ctx)
        openKiosk(ctx)
        Log.i(TAG, "entered kiosk mode (local=${BuildConfig.LOCAL_DEV})")
    }

    @Synchronized
    fun enterMaintenance(ctx: Context, minutes: Int) {
        if (isDeviceOwner(ctx)) {
            val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
            val admin = adminComponent(ctx)
            val pkg = ctx.packageName
            KIOSK_RESTRICTIONS.forEach { runCatching { dpm.clearUserRestriction(admin, it) } }
            runCatching {
                dpm.setStatusBarDisabled(admin, false)
                dpm.setKeyguardDisabled(admin, false)
                // setLockTaskPackages は呼ばない。許可済みタスクが前面にあると再ロックされるため。
                dpm.setUninstallBlocked(admin, pkg, false)
                dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1")
                dpm.clearPackagePersistentPreferredActivities(admin, pkg)
            }
            hideUnneededApps(ctx, dpm, admin, hide = false)
        }
        MimamoriApp.sessionOf(ctx).scheduleMaintenanceReturn(minutes)
        // モード通知で KioskActivity がロックタスクを止めて案内画面を開く。DPM 操作が終わってから通知する。
        MimamoriApp.sessionOf(ctx).setMode(Mode.MAINTENANCE)
        if (!KioskActivity.alive) {
            ctx.startActivity(
                Intent(ctx, MaintenanceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        Log.i(TAG, "entered maintenance mode for $minutes min")
    }

    fun exitToSetup(ctx: Context) {
        if (isDeviceOwner(ctx)) {
            val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
            val admin = adminComponent(ctx)
            KIOSK_RESTRICTIONS.forEach { runCatching { dpm.clearUserRestriction(admin, it) } }
            runCatching { dpm.setLockTaskPackages(admin, emptyArray()) }
            runCatching { dpm.setStatusBarDisabled(admin, false) }
            runCatching { dpm.setKeyguardDisabled(admin, false) }
            runCatching { dpm.setUninstallBlocked(admin, ctx.packageName, false) }
            runCatching { dpm.setPermittedAccessibilityServices(admin, null) }
            runCatching { dpm.clearPackagePersistentPreferredActivities(admin, ctx.packageName) }
            hideUnneededApps(ctx, dpm, admin, hide = false)
        }
        ctx.startActivity(Intent(ctx, SetupActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    /** バッテリーセーバーの自動発動しきい値を0へ。発動中なら解除を試みる (設計書 8章 段1/段2)。 */
    fun ensureBatterySaverSuppressed(ctx: Context) {
        runCatching {
            Settings.Global.putInt(ctx.contentResolver, "low_power_trigger_level", 0)
        }
        val power = ctx.getSystemService(android.os.PowerManager::class.java)
        if (power?.isPowerSaveMode == true) {
            runCatching { Settings.Global.putInt(ctx.contentResolver, "low_power", 0) }
            Log.i(TAG, "power save was on; tried to turn off, now=${power.isPowerSaveMode}")
        }
    }

    private fun hideUnneededApps(ctx: Context, dpm: DevicePolicyManager, admin: ComponentName, hide: Boolean) {
        if (BuildConfig.LOCAL_DEV) return
        runCatching { dpm.setApplicationHidden(admin, "com.android.vending", false) }
        RAKUTEN_OPTIONAL_APPS.forEach { pkg -> runCatching { dpm.setApplicationHidden(admin, pkg, true) } }
        val pm = ctx.packageManager
        val targets = HIDE_CANDIDATES.toMutableSet()
        // カメラアプリも隠す (設定/SystemUI/GMS は隠さない)
        runCatching {
            val camera = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            pm.resolveActivity(camera, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.let { targets.add(it) }
        }
        targets.remove(ctx.packageName)
        targets.forEach { pkg ->
            runCatching {
                pm.getPackageInfo(pkg, 0)
                dpm.setApplicationHidden(admin, pkg, hide)
            }
        }
    }

    private fun openKiosk(ctx: Context) {
        ctx.startActivity(
            Intent(ctx, KioskActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }
}
