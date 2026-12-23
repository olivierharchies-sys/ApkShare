package com.example.apkshare

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.IntentCompat
import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Fichier à envoyer ; [temp] est supprimé après l'envoi. */
class SendItem(val uri: Uri, val name: String, val temp: File? = null)

/** Applis en APK fractionnés : archive « .apks » (zip contenant base + splits). */
object ApkBundle {

    fun isBundle(name: String) = name.endsWith(".apks", ignoreCase = true)

    fun isInstallable(name: String) = name.endsWith(".apk", ignoreCase = true) || isBundle(name)

    fun tempDir(context: Context): File = File(context.cacheDir, "apps").apply { mkdirs() }

    /** À appeler hors du thread principal. */
    fun export(context: Context, app: ApplicationInfo): SendItem {
        val pm = context.packageManager
        val version = pm.getPackageInfo(app.packageName, 0).versionName ?: ""
        val base = "${pm.getApplicationLabel(app)} $version".trim()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        val splits = app.splitSourceDirs.orEmpty()
        if (splits.isEmpty()) return SendItem(Uri.fromFile(File(app.sourceDir)), "$base.apk")

        val zip = File(tempDir(context), "${app.packageName}-${System.nanoTime()}.apks")
        try {
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                out.setLevel(Deflater.NO_COMPRESSION)
                for (path in listOf(app.sourceDir) + splits) {
                    val apk = File(path)
                    out.putNextEntry(ZipEntry(apk.name))
                    apk.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        } catch (e: Exception) {
            zip.delete()
            throw e
        }
        return SendItem(Uri.fromFile(zip), "$base.apks", zip)
    }

    /** Installe une archive .apks ; Android demande ensuite la confirmation. */
    fun install(activity: Activity, file: File, onError: (String) -> Unit) {
        val context = activity.applicationContext
        Thread {
            val installer = context.packageManager.packageInstaller
            var sessionId = -1
            try {
                ZipFile(file).use { zip ->
                    val apks = zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                        .toList()
                    require(apks.isNotEmpty()) { "aucun APK dans l'archive" }
                    sessionId = installer.createSession(
                        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    )
                    installer.openSession(sessionId).use { session ->
                        apks.forEachIndexed { i, entry ->
                            session.openWrite("$i.apk", 0, entry.size).use { out ->
                                zip.getInputStream(entry).use { it.copyTo(out) }
                                session.fsync(out)
                            }
                        }
                        // L'installateur complète l'intent : il doit être modifiable
                        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                        val result = PendingIntent.getBroadcast(
                            context, sessionId,
                            Intent(context, InstallResultReceiver::class.java),
                            PendingIntent.FLAG_UPDATE_CURRENT or mutable
                        )
                        session.commit(result.intentSender)
                    }
                }
            } catch (e: Exception) {
                if (sessionId != -1) {
                    try {
                        installer.abandonSession(sessionId)
                    } catch (e2: Exception) {
                        // session déjà fermée
                    }
                }
                activity.runOnUiThread { onError("Installation impossible : ${e.message}") }
            }
        }.start()
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE
        )
        val text = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(
                    intent, Intent.EXTRA_INTENT, Intent::class.java
                ) ?: return
                try {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                } catch (e: Exception) {
                    "Impossible d'ouvrir la confirmation d'installation."
                }
            }
            PackageInstaller.STATUS_SUCCESS -> "Application installée."
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation annulée."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Application incompatible avec cet appareil."
            else -> "Échec : " +
                (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "installation refusée")
        }
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
}
