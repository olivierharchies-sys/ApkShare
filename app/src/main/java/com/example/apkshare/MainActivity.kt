package com.example.apkshare

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.apkshare.databinding.ActivityMainBinding
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val client by lazy { Nearby.getConnectionsClient(this) }

    private val serviceId = "com.example.apkshare.SERVICE"
    private val strategy = Strategy.P2P_POINT_TO_POINT

    private var endpointId: String? = null
    private var pendingInstall: File? = null

    // Réception : association id de payload -> nom de fichier / payload fichier
    private val incomingNames = mutableMapOf<Long, String>()
    private val incomingFiles = mutableMapOf<Long, Payload>()
    private val completedIds = mutableSetOf<Long>()

    // « Envoyer plus tard » : fichiers copiés dans filesDir/outbox, envoyés une seule fois
    // à la prochaine connexion en tant qu'émetteur, puis supprimés de la file.
    private var isSender = false
    private val outboxDir: File
        get() = File(filesDir, "outbox").apply { mkdirs() }

    /** Transfert en cours (envoi ou réception). */
    private class Transfer(
        val name: String,
        val sending: Boolean,
        val queueFile: File? = null,   // fichier de la file « plus tard »
        val temp: File? = null         // archive temporaire à supprimer
    ) {
        var speed = 0.0                // octets par seconde, lissé
        private var lastTime = SystemClock.elapsedRealtime()
        private var lastBytes = 0L

        /** Renvoie vrai quand l'affichage mérite d'être rafraîchi. */
        fun update(bytes: Long): Boolean {
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastTime
            if (elapsed < 500) return false
            val current = (bytes - lastBytes) * 1000.0 / elapsed
            speed = if (speed == 0.0) current else speed * 0.7 + current * 0.3
            lastTime = now
            lastBytes = bytes
            return true
        }
    }

    private val transfers = linkedMapOf<Long, Transfer>()   // id de payload -> transfert
    private val toSend = mutableListOf<SendItem>()          // à envoyer dès la connexion
    private val io = Executors.newSingleThreadExecutor()    // copies hors du thread principal

    // Appareils trouvés pendant la recherche : id -> nom
    private val devices = linkedMapOf<String, String>()
    private var deviceAdapter: ArrayAdapter<String>? = null
    private var deviceDialog: AlertDialog? = null
    private var codeDialog: AlertDialog? = null
    private var connecting = false
    private var searching = false

    private val receivedFiles = mutableListOf<File>()
    private lateinit var listAdapter: ArrayAdapter<String>

    // ---------- Vérification / correction de la configuration ----------

    private class Check(
        val label: String,
        val ok: Boolean,
        val required: Boolean,
        val fix: () -> Unit
    )

    private var pendingReady: (() -> Unit)? = null   // action à lancer quand tout est prêt
    private var reportMode = false                    // mode « rapport » (bouton Vérifier)
    private var awaitingSettings = false              // on revient d'un écran de réglages
    private var checkDialog: AlertDialog? = null

    private fun requiredPermissions(): Array<String> {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        // Nearby Connections exige la localisation sur toutes les versions (erreur 8034 sinon)
        perms += Manifest.permission.ACCESS_FINE_LOCATION
        perms += Manifest.permission.ACCESS_COARSE_LOCATION
        return perms.toTypedArray()
    }

    private fun buildChecks(): List<Check> {
        val list = mutableListOf<Check>()

        // 1. Permissions de l'appli
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        list += Check("Permissions de l'appli (appareils à proximité)", missing.isEmpty(), true) {
            permissionLauncher.launch(missing.toTypedArray())
        }

        // 2. Bluetooth
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) && adapter != null) {
            list += Check("Bluetooth activé", adapter.isEnabled, true) {
                try {
                    bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (e: Exception) {
                    openSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
            }
        }

        // 3. Wi-Fi
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI) && wifi != null) {
            list += Check("Wi-Fi activé", wifi.isWifiEnabled, true) {
                if (Build.VERSION.SDK_INT >= 29) {
                    openSettings(
                        Intent(Settings.Panel.ACTION_WIFI),
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    wifi.isWifiEnabled = true
                    binding.root.postDelayed({ resume() }, 1500)
                }
            }
        }

        // 4. Localisation (nécessaire à la recherche d'appareils ; absente sur beaucoup de TV)
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION)) {
            val lm = getSystemService(LocationManager::class.java)
            if (lm != null) {
                list += Check("Localisation activée", LocationManagerCompat.isLocationEnabled(lm), true) {
                    openSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
            }
        }

        // 5. Batterie (recommandé : évite que le système coupe la connexion)
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null) {
            list += Check(
                "Économie de batterie désactivée pour ApkShare (recommandé)",
                pm.isIgnoringBatteryOptimizations(packageName),
                false
            ) {
                openSettings(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    ),
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
            }
        }

        // 6. Installation d'applications inconnues (recommandé)
        list += Check(
            "Installation d'applications inconnues autorisée (recommandé)",
            packageManager.canRequestPackageInstalls(),
            false
        ) { openUnknownSourcesSettings() }

        // 7. Stockage public des fichiers reçus (Android 10 et moins)
        if (Build.VERSION.SDK_INT <= 29) {
            list += Check(
                "Enregistrement dans Téléchargements (recommandé)",
                ReceivedStorage.canUsePublic(this),
                false
            ) {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    )
                )
            }
        }

        // 8. Notification de transfert (Android 13 et plus)
        if (Build.VERSION.SDK_INT >= 33) {
            list += Check(
                "Notifications autorisées (recommandé)",
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED,
                false
            ) { permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
        }

        return list
    }

    private fun manufacturerTips(): String? {
        return when (Build.MANUFACTURER.lowercase()) {
            "samsung" ->
                "Samsung : si l'installation est bloquée, désactivez « Blocage automatique » " +
                    "(Paramètres > Sécurité et confidentialité)."
            "xiaomi", "redmi", "poco" ->
                "Xiaomi : autorisez « Démarrage automatique » pour ApkShare, mettez la batterie sur " +
                    "« Aucune restriction » et vérifiez « Vérification de sécurité » si l'installation échoue."
            else -> null
        }
    }

    /** Lance l'action quand la configuration obligatoire est bonne, sinon propose de corriger. */
    private fun ensureReady(onReady: () -> Unit) {
        reportMode = false
        pendingReady = onReady
        evaluate()
    }

    private fun showReport() {
        pendingReady = null
        reportMode = true
        evaluate()
    }

    private fun resume() {
        if (pendingReady != null || reportMode) evaluate()
    }

    private fun evaluate() {
        val checks = buildChecks()
        val blocking = checks.filter { !it.ok && (it.required || reportMode) }

        if (blocking.isEmpty() && !reportMode) {
            val action = pendingReady
            pendingReady = null
            action?.invoke()
            return
        }

        val sb = StringBuilder()
        for (c in checks) {
            sb.append(if (c.ok) "✓ " else if (c.required) "✗ " else "⚠ ")
                .append(c.label).append('\n')
        }
        if (reportMode) {
            if (blocking.isEmpty()) sb.append("\nTout est configuré.")
            manufacturerTips()?.let { sb.append("\n\n").append(it) }
        }

        checkDialog?.dismiss()
        val builder = AlertDialog.Builder(this)
            .setTitle(if (reportMode) "Configuration du téléphone" else "Configuration nécessaire")
            .setMessage(sb.toString().trim())
            .setCancelable(false)
        if (blocking.isNotEmpty()) {
            builder.setPositiveButton("Corriger") { _, _ -> blocking.first().fix() }
        }
        builder.setNegativeButton(if (reportMode) "Fermer" else "Annuler") { _, _ ->
            pendingReady = null
            if (!reportMode) clearToSend()
            reportMode = false
        }
        checkDialog = builder.show()
    }

    private fun openSettings(vararg intents: Intent) {
        for (intent in intents) {
            try {
                awaitingSettings = true
                startActivity(intent)
                return
            } catch (e: Exception) {
                // on essaie l'écran suivant
            }
        }
        awaitingSettings = false
        setStatus("Impossible d'ouvrir les réglages : faites-le à la main dans Paramètres.")
        resume()
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) {
                resume()
            } else {
                // « Ne plus demander » : il faut passer par les réglages de l'appli
                val permanent = result.filter { !it.value }.keys
                    .any { !shouldShowRequestPermissionRationale(it) }
                if (permanent) {
                    setStatus("Autorisez les permissions manquantes dans les réglages de l'appli.")
                    openSettings(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    resume()
                }
            }
        }

    private val bluetoothLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { resume() }

    // ---------- Cycle de vie ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Affichage plein écran (Android 15) : on décale le contenu sous la barre d'état
        val root = binding.root
        val padL = root.paddingLeft
        val padT = root.paddingTop
        val padR = root.paddingRight
        val padB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(padL + bars.left, padT + bars.top, padR + bars.right, padB + bars.bottom)
            insets
        }

        listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        binding.receivedList.adapter = listAdapter
        binding.receivedList.setOnItemClickListener { _, _, position, _ ->
            openReceived(receivedFiles[position])
        }

        migrateReceived()
        loadReceivedFiles()

        binding.checkButton.setOnClickListener { showReport() }
        binding.receiveButton.setOnClickListener { ensureReady { startReceiving() } }
        binding.sendButton.setOnClickListener { ensureReady { startSending() } }
        binding.pickButton.setOnClickListener {
            try {
                pickFiles.launch(arrayOf("*/*"))
            } catch (e: Exception) {
                // Android TV : pas de sélecteur de fichiers sur beaucoup de modèles
                setStatus("Aucun sélecteur sur cet appareil : passez par le gestionnaire de fichiers.")
            }
        }
        binding.appsButton.setOnClickListener { showInstalledApps() }
        binding.cancelButton.setOnClickListener { showCancelDialog() }
        binding.stopButton.setOnClickListener {
            clearToSend()
            stopAll()
            setStatus("Arrêté.")
        }
        binding.laterButton.setOnClickListener { showOutboxDialog() }
        refreshLaterButton()
        binding.fileManagerButton.setOnClickListener {
            startActivity(Intent(this, FileManagerActivity::class.java))
        }

        // Au premier affichage : si quelque chose d'obligatoire manque, on l'indique tout de suite
        if (savedInstanceState == null && buildChecks().any { !it.ok && it.required }) {
            showReport()
        }
        handleIntent(intent, savedInstanceState == null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent, true)
    }

    /** Fichiers venant du gestionnaire de fichiers ou du menu « Partager » d'Android. */
    private fun handleIntent(intent: Intent, fresh: Boolean) {
        val files = handoff
        handoff = emptyList()
        if (files.isNotEmpty()) {
            sendItems(files.map { SendItem(Uri.fromFile(it), it.name) })
            return
        }
        if (!fresh || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            )
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                intent, Intent.EXTRA_STREAM, Uri::class.java
            ).orEmpty()
            else -> return
        }
        // content:// uniquement : une autre appli ne doit pas désigner nos fichiers privés
        val items = uris.filter { it.scheme == "content" }.map { SendItem(it, queryName(it)) }
        if (items.isEmpty()) setStatus("Ce contenu ne peut pas être envoyé.") else sendItems(items)
    }

    override fun onResume() {
        super.onResume()
        // Le gestionnaire de fichiers a pu modifier les fichiers reçus ou la file d'envoi
        loadReceivedFiles()
        refreshLaterButton()
        // Retour des paramètres « Sources inconnues » : on relance l'installation
        val file = pendingInstall
        if (file != null && packageManager.canRequestPackageInstalls()) {
            pendingInstall = null
            installApk(file)
        }
        // Retour d'un écran de réglages ouvert par la vérification
        if (awaitingSettings) {
            awaitingSettings = false
            resume()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        checkDialog?.dismiss()
        clearToSend()
        stopAll()
        io.shutdown()   // les copies déjà lancées se terminent
    }

    // ---------- Réception (annonce) ----------

    private fun startReceiving() {
        clearToSend()
        stopAll()
        isSender = false
        setActive(true)
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        client.startAdvertising(Build.MODEL, serviceId, connectionCallback, options)
            .addOnSuccessListener { setStatus("En attente d'un téléphone émetteur…") }
            .addOnFailureListener {
                setActive(false)
                setStatus("Erreur d'annonce : ${it.message}")
            }
    }

    // ---------- Envoi (découverte) ----------

    private fun startSending() {
        stopAll()
        isSender = true
        searching = true
        setActive(true)
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        client.startDiscovery(serviceId, discoveryCallback, options)
            .addOnSuccessListener { setStatus("Recherche d'un téléphone récepteur…") }
            .addOnFailureListener {
                searching = false
                setActive(false)
                setStatus("Erreur de recherche : ${it.message}")
            }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (!searching) return
            devices[id] = info.endpointName
            if (!connecting) showDeviceDialog()
        }

        override fun onEndpointLost(id: String) {
            if (devices.remove(id) == null || connecting) return
            if (devices.isEmpty()) {
                deviceDialog?.dismiss()
                setStatus("Appareil perdu, recherche en cours…")
            } else {
                refreshDeviceList()
            }
        }
    }

    private fun refreshDeviceList() {
        val adapter = deviceAdapter ?: return
        adapter.clear()
        // Deux appareils du même modèle : on ajoute l'identifiant pour les distinguer
        adapter.addAll(devices.map { (id, name) ->
            if (devices.values.count { it == name } > 1) "$name ($id)" else name
        })
    }

    private fun showDeviceDialog() {
        if (isFinishing || isDestroyed) return
        if (deviceDialog?.isShowing != true) {
            val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
            deviceAdapter = adapter
            deviceDialog = AlertDialog.Builder(this)
                .setTitle("Envoyer à…")
                .setAdapter(adapter) { _, which ->
                    devices.keys.elementAtOrNull(which)?.let { connectTo(it) }
                }
                .setNegativeButton("Annuler") { _, _ ->
                    clearToSend()
                    stopAll()
                    setStatus("Envoi annulé.")
                }
                .setCancelable(false)
                .show()
        }
        refreshDeviceList()
    }

    private fun connectTo(id: String) {
        connecting = true
        setStatus("Connexion à ${devices[id]}…")
        client.requestConnection(Build.MODEL, id, connectionCallback)
            .addOnFailureListener { connectionFailed("Échec de connexion : ${it.message}") }
    }

    private fun connectionFailed(message: String) {
        connecting = false
        setStatus(message)
        if (searching && devices.isNotEmpty()) showDeviceDialog()
    }

    // ---------- Connexion ----------

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (isFinishing || isDestroyed) return
            // Sécurité : les deux écrans doivent afficher le même code
            codeDialog?.dismiss()
            codeDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Connexion avec ${info.endpointName}")
                .setMessage("Vérifiez que ce code est identique sur les deux téléphones :\n\n${info.authenticationDigits}")
                .setCancelable(false)
                .setPositiveButton("Accepter") { _, _ ->
                    client.acceptConnection(id, payloadCallback)
                }
                .setNegativeButton("Refuser") { _, _ ->
                    client.rejectConnection(id)
                }
                .show()
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            codeDialog?.dismiss()
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    endpointId = id
                    connecting = false
                    searching = false
                    devices.clear()
                    deviceDialog?.dismiss()
                    client.stopAdvertising()
                    client.stopDiscovery()
                    setStatus("Connecté. Vous pouvez envoyer ou recevoir des fichiers.")
                    if (isSender) sendOutbox()
                    flushToSend()
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED ->
                    connectionFailed("Connexion refusée.")
                else -> connectionFailed("Connexion échouée.")
            }
        }

        override fun onDisconnected(id: String) {
            if (id != endpointId) return   // ancienne connexion, déjà fermée par stopAll
            endpointId = null
            val interrupted = transfers.size
            clearTransfers()
            setActive(false)
            setStatus(
                if (interrupted > 0) "Déconnecté : $interrupted transfert(s) interrompu(s)."
                else "Déconnecté."
            )
        }
    }

    private fun stopAll() {
        searching = false
        connecting = false
        devices.clear()
        deviceDialog?.dismiss()
        codeDialog?.dismiss()
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        endpointId = null
        clearTransfers()   // les fichiers non envoyés restent dans la file
        setActive(false)
    }

    /** Écran allumé et service de premier plan pendant la recherche, la connexion et le transfert. */
    private fun setActive(active: Boolean) {
        if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            TransferService.start(this)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            TransferService.stop(this)
        }
    }

    // ---------- Suivi des transferts ----------

    private fun clearTransfers() {
        transfers.values.forEach { it.temp?.delete() }
        transfers.clear()
        incomingFiles.keys.toList().forEach { dropIncoming(it) }
        incomingNames.clear()
        completedIds.clear()
        refreshTransferUi()
        binding.progressBar.progress = 0
    }

    /** Réception abandonnée : on supprime aussi le fichier partiel de Nearby. */
    private fun dropIncoming(payloadId: Long) {
        incomingNames.remove(payloadId)
        completedIds.remove(payloadId)
        incomingFiles.remove(payloadId)?.let { payload -> io.execute { deleteTemporary(payload) } }
    }

    private fun deleteTemporary(payload: Payload) {
        try {
            val file = payload.asFile() ?: return
            file.asParcelFileDescriptor().close()
            file.asUri()?.let { contentResolver.delete(it, null, null) }
        } catch (e: Exception) {
            // déjà supprimé
        }
    }

    private fun refreshTransferUi() {
        val visibility = if (transfers.isEmpty()) View.GONE else View.VISIBLE
        binding.cancelButton.visibility = visibility
        binding.progressText.visibility = visibility
        if (transfers.isEmpty()) binding.progressText.text = ""
    }

    private fun transferName(id: Long, t: Transfer) =
        if (t.sending) t.name else incomingNames[id] ?: "fichier"

    private fun showProgress(id: Long, t: Transfer, done: Long, total: Long) {
        if (total <= 0) return
        binding.progressBar.progress = (done * 100 / total).toInt()
        if (!t.update(done)) return
        val text = StringBuilder(if (t.sending) "↑ " else "↓ ")
            .append(transferName(id, t)).append("\n")
            .append(Formatter.formatShortFileSize(this, done)).append(" / ")
            .append(Formatter.formatShortFileSize(this, total))
        if (t.speed >= 1) {
            val left = ((total - done) / t.speed).toLong()
            text.append(" · ").append(Formatter.formatShortFileSize(this, t.speed.toLong()))
                .append("/s · reste ").append(left / 60).append(" min ").append(left % 60).append(" s")
        }
        binding.progressText.text = text
    }

    private fun showCancelDialog() {
        val entries = transfers.toList()
        if (entries.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Quel transfert annuler ?")
            .setItems(entries.map { (id, t) -> transferName(id, t) }.toTypedArray()) { _, which ->
                client.cancelPayload(entries[which].first)
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    // ---------- Envoi de fichiers ----------

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            sendItems(uris.map { SendItem(it, queryName(it)) })
        }

    private fun queryName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
        } catch (e: Exception) {
            // fournisseur défaillant : on prend le nom de l'adresse
        }
        return uri.lastPathSegment ?: "fichier"
    }

    /** Envoie tout de suite si connecté, sinon cherche d'abord un récepteur. */
    private fun sendItems(items: List<SendItem>) {
        if (items.isEmpty()) return
        toSend += items
        when {
            endpointId != null -> flushToSend()
            searching -> setStatus("${toSend.size} fichier(s) prêts, choisissez le récepteur…")
            else -> ensureReady { startSending() }
        }
    }

    private fun clearToSend() {
        toSend.forEach { it.temp?.delete() }
        toSend.clear()
    }

    private fun flushToSend() {
        val target = endpointId ?: return
        val items = toSend.toList()
        toSend.clear()
        var failed = 0
        for (item in items) {
            try {
                val pfd = contentResolver.openFileDescriptor(item.uri, "r")
                    ?: throw IOException("fichier illisible")
                sendPayload(target, Payload.fromFile(pfd), Transfer(item.name, true, temp = item.temp))
            } catch (e: Exception) {
                item.temp?.delete()
                failed++
            }
        }
        if (items.isNotEmpty()) {
            setStatus(
                "Envoi de ${items.size - failed} fichier(s)…" +
                    if (failed > 0) " $failed illisible(s)." else ""
            )
        }
    }

    private fun sendPayload(target: String, payload: Payload, transfer: Transfer) {
        transfers[payload.id] = transfer
        refreshTransferUi()
        // On annonce d'abord le nom associé à l'id du payload fichier
        val header = "${payload.id}|${transfer.name}".toByteArray(Charsets.UTF_8)
        client.sendPayload(target, Payload.fromBytes(header))
        client.sendPayload(target, payload).addOnFailureListener {
            if (transfers.remove(payload.id) != null) {
                transfer.temp?.delete()
                refreshTransferUi()
                setStatus("Échec de l'envoi de ${transfer.name} : ${it.message}")
            }
        }
    }

    // ---------- Applis installées ----------

    private fun showInstalledApps() {
        setStatus("Lecture des applis installées…")
        io.execute {
            val pm = packageManager
            val apps = listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)
                .flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0) }
                .map { it.activityInfo.applicationInfo }
                .distinctBy { it.packageName }
                .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
                .map { pm.getApplicationLabel(it).toString() to it }
                .sortedBy { it.first.lowercase() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setStatus("${apps.size} appli(s) trouvée(s).")
                val checked = BooleanArray(apps.size)
                AlertDialog.Builder(this)
                    .setTitle("Applis à envoyer")
                    .setMultiChoiceItems(apps.map { it.first }.toTypedArray(), checked) { _, which, on ->
                        checked[which] = on
                    }
                    .setPositiveButton("Envoyer") { _, _ ->
                        exportApps(apps.filterIndexed { i, _ -> checked[i] }.map { it.second })
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
        }
    }

    private fun exportApps(apps: List<ApplicationInfo>) {
        if (apps.isEmpty()) return
        setStatus("Préparation de ${apps.size} appli(s)…")
        io.execute {
            val items = apps.mapNotNull {
                try {
                    ApkBundle.export(this, it)
                } catch (e: Exception) {
                    null
                }
            }
            runOnUiThread {
                if (isDestroyed) {
                    items.forEach { it.temp?.delete() }
                    return@runOnUiThread
                }
                if (items.size < apps.size) {
                    Toast.makeText(
                        this, "${apps.size - items.size} appli(s) illisible(s).", Toast.LENGTH_LONG
                    ).show()
                }
                sendItems(items)
            }
        }
    }

    // ---------- Envoyer plus tard ----------

    private val pickLater =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            addToOutbox(uris)
        }

    private fun outboxFiles(): List<File> =
        outboxDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: emptyList()

    private fun refreshLaterButton() {
        val n = outboxFiles().size
        binding.laterButton.text = if (n > 0) "Envoyer plus tard ($n en attente)" else "Envoyer plus tard"
    }

    /** Copie les fichiers choisis dans la file : ils restent disponibles même si l'original change. */
    private fun addToOutbox(uris: List<Uri>) {
        if (uris.isEmpty()) return
        setStatus("Ajout de ${uris.size} fichier(s) à la file…")
        Thread {
            var ok = 0
            for (uri in uris) {
                var dest: File? = null
                try {
                    val target = uniqueFile(outboxDir, File(queryName(uri)).name)
                    dest = target
                    val input = contentResolver.openInputStream(uri) ?: continue
                    input.use { i -> target.outputStream().use { o -> i.copyTo(o) } }
                    ok++
                } catch (e: Exception) {
                    dest?.delete()
                }
            }
            runOnUiThread {
                refreshLaterButton()
                setStatus(
                    if (ok == uris.size) "$ok fichier(s) ajouté(s). Ils partiront au prochain envoi."
                    else "$ok fichier(s) sur ${uris.size} ajouté(s)."
                )
                showOutboxDialog()
            }
        }.start()
    }

    private fun showOutboxDialog() {
        val files = outboxFiles()
        val builder = AlertDialog.Builder(this)
            .setTitle("Envoyer plus tard")
            .setPositiveButton("Ajouter des fichiers") { _, _ ->
                try {
                    pickLater.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    setStatus("Aucun sélecteur de fichiers sur cet appareil.")
                }
            }
            .setNegativeButton("Fermer", null)
        if (files.isEmpty()) {
            builder.setMessage(
                "Aucun fichier en attente.\n\nLes fichiers ajoutés ici seront envoyés une seule " +
                    "fois, au prochain envoi (bouton « Envoyer » puis connexion)."
            )
        } else {
            val labels = files.map { "${it.name}  (${Formatter.formatFileSize(this, it.length())})" }
            builder
                .setItems(labels.toTypedArray()) { _, which -> confirmRemoveFromOutbox(files[which]) }
                .setNeutralButton("Tout retirer") { _, _ ->
                    files.forEach { it.delete() }
                    refreshLaterButton()
                    showOutboxDialog()
                }
        }
        builder.show()
    }

    private fun confirmRemoveFromOutbox(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Retirer de la file ?")
            .setMessage(file.name)
            .setPositiveButton("Retirer") { _, _ ->
                file.delete()
                refreshLaterButton()
                showOutboxDialog()
            }
            .setNegativeButton("Annuler") { _, _ -> showOutboxDialog() }
            .show()
    }

    /** Envoie tous les fichiers en attente ; chacun est retiré de la file une fois reçu. */
    private fun sendOutbox() {
        val target = endpointId ?: return
        var started = 0
        for (file in outboxFiles()) {
            if (transfers.values.any { it.queueFile == file }) continue
            try {
                sendPayload(target, Payload.fromFile(file), Transfer(file.name, true, queueFile = file))
                started++
            } catch (e: Exception) {
                // fichier illisible : il reste dans la file
            }
        }
        if (started > 0) setStatus("Envoi de $started fichier(s) en attente…")
    }

    // ---------- Réception d'un fichier ----------

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val text = String(payload.asBytes() ?: return, Charsets.UTF_8)
                    val sep = text.indexOf('|')
                    if (sep > 0) {
                        val payloadId = text.substring(0, sep).toLongOrNull() ?: return
                        incomingNames[payloadId] = text.substring(sep + 1)
                        tryFinish(payloadId)
                    }
                }
                Payload.Type.FILE -> {
                    incomingFiles[payload.id] = payload
                    transfers[payload.id] = Transfer("", false)
                    refreshTransferUi()
                }
                else -> {}
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            // Les en-têtes (nom de fichier) ne sont pas suivis
            val payloadId = update.payloadId
            val transfer = transfers[payloadId] ?: return
            if (update.status == PayloadTransferUpdate.Status.IN_PROGRESS) {
                showProgress(payloadId, transfer, update.bytesTransferred, update.totalBytes)
                return
            }
            val name = transferName(payloadId, transfer)
            transfers.remove(payloadId)
            transfer.temp?.delete()
            refreshTransferUi()

            if (update.status == PayloadTransferUpdate.Status.SUCCESS) {
                binding.progressBar.progress = 100
                if (transfer.sending) {
                    // Envoi « plus tard » réussi : le fichier sort de la file (envoi unique)
                    if (transfer.queueFile?.delete() == true) refreshLaterButton()
                    val left = transfers.values.count { it.sending }
                    setStatus("Envoyé : $name" + if (left > 0) " (reste $left)" else "")
                } else {
                    completedIds += payloadId
                    tryFinish(payloadId)
                }
                return
            }

            // Échec ou annulation
            if (!transfer.sending) dropIncoming(payloadId)
            val what = if (update.status == PayloadTransferUpdate.Status.CANCELED) "Annulé" else "Échec"
            setStatus("$what : $name" + if (transfer.queueFile != null) " (reste en attente)" else "")
        }
    }

    private fun tryFinish(payloadId: Long) {
        val payload = incomingFiles[payloadId] ?: return
        val name = incomingNames[payloadId] ?: return
        if (payloadId !in completedIds) return

        incomingFiles.remove(payloadId)
        incomingNames.remove(payloadId)
        completedIds.remove(payloadId)

        setStatus("Enregistrement de $name…")
        io.execute {
            try {
                val dest = saveIncoming(payload, File(name).name) // File(name).name évite les « ../ »
                deleteTemporary(payload)
                runOnUiThread { if (!isDestroyed) onFileSaved(dest) }
            } catch (e: Exception) {
                // La copie temporaire est conservée : c'est la seule version du fichier
                runOnUiThread { setStatus("Erreur d'enregistrement : ${e.message}") }
            }
        }
    }

    /** Copie vers Téléchargements/ApkShare, ou vers le dossier privé si c'est impossible. */
    private fun saveIncoming(payload: Payload, name: String): File {
        val source = payload.asFile() ?: throw IOException("fichier absent")
        var error: Exception? = null
        for (dir in listOf(ReceivedStorage.dir(this), ReceivedStorage.privateDir(this)).distinct()) {
            val dest = uniqueFile(dir, name)
            try {
                val input = source.asUri()?.let { contentResolver.openInputStream(it) }
                    ?: FileInputStream(source.asParcelFileDescriptor().fileDescriptor)
                        .also { it.channel.position(0) }
                input.use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
                MediaScannerConnection.scanFile(applicationContext, arrayOf(dest.path), null, null)
                return dest
            } catch (e: Exception) {
                dest.delete()
                error = e
            }
        }
        throw error ?: IOException("aucun dossier disponible")
    }

    private fun onFileSaved(dest: File) {
        loadReceivedFiles()
        setStatus("Reçu : ${dest.name}")
        if (ApkBundle.isInstallable(dest.name)) {
            AlertDialog.Builder(this)
                .setTitle("Application reçue")
                .setMessage("Installer ${dest.name} maintenant ?")
                .setPositiveButton("Installer") { _, _ -> installApk(dest) }
                .setNegativeButton("Plus tard", null)
                .show()
        }
    }

    /** Déplace vers Téléchargements/ApkShare les fichiers reçus par les anciennes versions. */
    private fun migrateReceived() {
        io.execute {
            ApkBundle.tempDir(this).listFiles()?.forEach { it.delete() }
            val old = ReceivedStorage.privateDir(this)
            val target = ReceivedStorage.dir(this)
            val files = old.listFiles()?.filter { it.isFile }.orEmpty()
            if (target == old || files.isEmpty()) return@execute
            for (file in files) {
                val dest = uniqueFile(target, file.name)
                try {
                    file.copyTo(dest)
                    if (dest.length() == file.length()) file.delete() else dest.delete()
                } catch (e: Exception) {
                    dest.delete()   // l'original reste en place
                }
            }
            runOnUiThread { if (!isDestroyed) loadReceivedFiles() }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
            i++
        }
        return f
    }

    private fun loadReceivedFiles() {
        receivedFiles.clear()
        listAdapter.clear()
        val dirs = listOf(ReceivedStorage.dir(this), ReceivedStorage.privateDir(this)).distinct()
        dirs.flatMap { it.listFiles()?.toList().orEmpty() }.filter { it.isFile }
            .sortedByDescending { it.lastModified() }.forEach {
            receivedFiles.add(it)
            listAdapter.add(it.name)
        }
    }

    // ---------- Ouverture / installation ----------

    private fun openReceived(file: File) {
        if (ApkBundle.isInstallable(file.name)) {
            installApk(file)
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Aucune application pour ouvrir ce fichier.", Toast.LENGTH_LONG).show()
        }
    }

    private fun installApk(file: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            // Autorisation « Installer des applications inconnues » manquante
            pendingInstall = file
            AlertDialog.Builder(this)
                .setTitle("Autorisation requise")
                .setMessage(
                    "Pour installer un APK, autorisez ApkShare à installer des applications " +
                        "inconnues dans les paramètres qui vont s'ouvrir."
                )
                .setPositiveButton("Ouvrir les paramètres") { _, _ -> openUnknownSourcesSettings() }
                .setNegativeButton("Annuler") { _, _ -> pendingInstall = null }
                .show()
            return
        }
        if (ApkBundle.isBundle(file.name)) {
            setStatus("Préparation de l'installation…")
            ApkBundle.install(this, file) { setStatus(it) }
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            setStatus("Impossible de lancer l'installation : ${e.message}")
        }
    }

    // Écran dédié si disponible, sinon repli (certains Android TV n'ont pas cet écran)
    private fun openUnknownSourcesSettings() {
        openSettings(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
    }

    private fun setStatus(text: String) {
        binding.statusText.text = text
    }

    companion object {
        /** Fichiers confiés par le gestionnaire de fichiers pour un envoi immédiat. */
        var handoff: List<File> = emptyList()
    }
}
