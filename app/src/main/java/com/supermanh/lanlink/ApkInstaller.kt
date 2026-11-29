package com.supermanh.lanlink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File

object ApkInstaller {
    private const val CH_ID = "lanlink_apk_install"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var pendingApkPath: String? = null

    fun canInstallPackages(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun buildInstallIntent(ctx: Context, apkFile: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    fun promptInstall(ctx: Context, apkFile: File, displayName: String) {
        if (!apkFile.exists() || apkFile.length() <= 0L) return
        val appCtx = ctx.applicationContext
        mainHandler.post {
            if (!canInstallPackages(appCtx)) {
                pendingApkPath = apkFile.absolutePath
                Toast.makeText(
                    appCtx,
                    "📦 Nhận $displayName từ PC — hãy bật 'Cho phép từ nguồn này' 1 lần để cài ngay!",
                    Toast.LENGTH_LONG
                ).show()
                val relay = Intent(appCtx, InstallRelayActivity::class.java).apply {
                    putExtra("apk_path", apkFile.absolutePath)
                    putExtra("apk_name", displayName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                postInstallNotification(appCtx, relay, "Cấp quyền & cài $displayName")
                try {
                    val launchCtx = LanControlService.instance ?: appCtx
                    launchCtx.startActivity(relay)
                } catch (_: Exception) {}
                return@post
            }

            val installIntent = buildInstallIntent(appCtx, apkFile)
            postInstallNotification(appCtx, installIntent, "Nhấn để cài đặt $displayName")
            Toast.makeText(appCtx, "📦 Đang mở cài đặt: $displayName", Toast.LENGTH_SHORT).show()
            try {
                // Ưu tiên gọi từ AccessibilityService (nếu đang bật) để vượt giới hạn mở nền của Android 10-15
                val launchCtx = LanControlService.instance ?: appCtx
                launchCtx.startActivity(installIntent)
            } catch (_: Exception) {}
        }
    }

    private fun postInstallNotification(ctx: Context, targetIntent: Intent, title: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CH_ID, "Cài đặt APK từ PC", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getActivity(ctx, 2026, targetIntent, flags)
            val notif = NotificationCompat.Builder(ctx, CH_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("📦 $title")
                .setContentText("Đã truyền xong từ PC qua LAN Link")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(2026, notif)
        } catch (_: Exception) {}
    }
}

class InstallRelayActivity : AppCompatActivity() {
    private var askedPerm = false
    private var apkPath: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apkPath = intent.getStringExtra("apk_path") ?: ApkInstaller.pendingApkPath.orEmpty()
        if (apkPath.isEmpty()) {
            finish()
            return
        }
        checkAndProceed()
    }

    override fun onResume() {
        super.onResume()
        if (askedPerm) {
            checkAndProceed()
        }
    }

    private fun checkAndProceed() {
        val f = File(apkPath)
        if (!f.exists()) {
            finish()
            return
        }
        if (ApkInstaller.canInstallPackages(this)) {
            ApkInstaller.pendingApkPath = null
            try {
                startActivity(ApkInstaller.buildInstallIntent(this, f))
            } catch (_: Exception) {}
            finish()
        } else if (!askedPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            askedPerm = true
            try {
                val i = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                startActivity(i)
            } catch (_: Exception) {
                finish()
            }
        } else {
            finish()
        }
    }
}
