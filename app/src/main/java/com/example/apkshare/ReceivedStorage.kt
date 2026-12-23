package com.example.apkshare

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File

/** Fichiers reçus : Téléchargements/ApkShare si possible, sinon dossier privé de l'appli. */
object ReceivedStorage {

    fun privateDir(context: Context): File =
        File(context.filesDir, "received").apply { mkdirs() }

    fun canUsePublic(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 30 || ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    fun dir(context: Context): File {
        val public = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ApkShare"
        )
        return if (canUsePublic(context) && (public.isDirectory || public.mkdirs())) public
        else privateDir(context)
    }
}
