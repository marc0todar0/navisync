package eu.todaro.navisync.sync

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.todaro.navisync.NaviSyncApp
import eu.todaro.navisync.data.store.SettingsStore
import eu.todaro.navisync.data.subsonic.SubsonicClient
import eu.todaro.navisync.data.subsonic.humanMessage
import eu.todaro.navisync.push.PlayerBridge
import eu.todaro.navisync.push.PushPayload
import eu.todaro.navisync.push.PushWorker
import eu.todaro.navisync.domain.PushProgress
import kotlinx.coroutines.CancellationException
import eu.todaro.navisync.domain.ServerConfig
import eu.todaro.navisync.domain.SyncProgress
import kotlinx.coroutines.flow.first
import java.io.File

class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val store = SettingsStore(appContext)
    private val notifManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override suspend fun doWork(): Result {
        val config = store.configFlow.first()
        if (!config.isComplete) return Result.failure()
        val password = store.readPassword()

        SyncBus.setRunning(true)
        // L'avvio del foreground service può fallire su Android 14/15 (restrizioni FGS):
        // non deve mai far cadere il sync, che può comunque proseguire in background.
        runCatching { setForeground(foregroundInfo(SyncProgress(phase = SyncProgress.Phase.INDEXING))) }

        return try {
            val client = SubsonicClient(config.baseUrl, config.username, password)
            if (inputData.getBoolean(KEY_PUSH_FIRST, false) && !pushFirst(client, config)) {
                return Result.failure()
            }
            val engine = SyncEngine(client, File(config.rootFolder), config)
            engine.run { progress ->
                SyncBus.update(progress)
                runCatching { setForeground(foregroundInfo(progress)) }
            }
            // I file in locale possono essere cambiati: fai ricaricare la libreria ai player.
            PlayerBridge.notifySyncFinished(applicationContext)
            Result.success()
        } catch (e: Exception) {
            SyncBus.update(
                SyncBus.progress.value.copy(
                    phase = SyncProgress.Phase.FAILED,
                    error = humanMessage(e),
                )
            )
            Result.failure()
        } finally {
            SyncBus.setRunning(false)
        }
    }

    /**
     * Prima del download carica le playlist mandate da un player, in questo stesso worker: un
     * secondo worker in catena partirebbe in background senza poter avviare il foreground service,
     * e con il Risparmio dati attivo resterebbe senza rete. Restituisce false se il server non
     * risponde: in quel caso non ha senso neanche scaricare.
     */
    private suspend fun pushFirst(client: SubsonicClient, config: ServerConfig): Boolean {
        if (!PushWorker.isReachable(client)) {
            val message =
                "Server non raggiungibile entro ${PushWorker.PING_TIMEOUT_MS / 1000} s, sync annullato"
            SyncBus.update(SyncProgress(phase = SyncProgress.Phase.FAILED, error = message))
            PushWorker.notifyResult(applicationContext, "Sync annullato", message)
            return false
        }
        val playlists = PushPayload.load(applicationContext)
        if (playlists.isEmpty()) return true
        PushBus.setPlans(emptyList())
        PushBus.setRunning(true)
        try {
            val report = PushWorker.push(
                client, config.syncFavorites, config.favoritesPlaylistName, playlists,
            ) { p ->
                runCatching { setForeground(pushForegroundInfo(p.done, p.total)) }
            }
            PushWorker.notifyResult(
                applicationContext, PushWorker.summary(report), report.log.dropLast(1).joinToString("\n"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Un push fallito non blocca il download: l'errore arriva con la notifica.
            val message = humanMessage(e)
            PushBus.update(PushProgress(phase = PushProgress.Phase.FAILED, error = message))
            PushWorker.notifyResult(applicationContext, "Sync playlist fallito", message)
        } finally {
            PushBus.setRunning(false)
        }
        return true
    }

    private fun pushForegroundInfo(done: Int, total: Int): ForegroundInfo {
        val notif: Notification = NotificationCompat.Builder(applicationContext, NaviSyncApp.CHANNEL_ID)
            .setContentTitle("NaviSync")
            .setContentText(if (total > 0) "Carico le playlist $done/$total" else "Sync playlist…")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setProgress(total, done, total == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notif)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(SyncProgress(phase = SyncProgress.Phase.INDEXING))

    private fun foregroundInfo(p: SyncProgress): ForegroundInfo {
        val text = when (p.phase) {
            SyncProgress.Phase.INDEXING -> "Indicizzazione…"
            SyncProgress.Phase.DOWNLOADING -> "Download ${p.doneFiles}/${p.totalFiles}"
            SyncProgress.Phase.PLAYLISTS -> "Esporto playlist…"
            else -> "Sync in corso…"
        }
        val notif: Notification = NotificationCompat.Builder(applicationContext, NaviSyncApp.CHANNEL_ID)
            .setContentTitle("NaviSync")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(p.totalFiles, p.doneFiles, p.phase == SyncProgress.Phase.INDEXING)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val NOTIF_ID = 42
        const val WORK_NAME = "navisync_sync"

        private const val KEY_PUSH_FIRST = "push_first"

        /**
         * Carica le playlist salvate in [PushPayload] e poi scarica la musica, in un unico worker
         * nella coda del sync: non gira mai insieme a un altro sync.
         */
        fun enqueuePushThenDownload(context: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(androidx.work.workDataOf(KEY_PUSH_FIRST to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
                req,
            )
        }

        fun request() = OneTimeWorkRequestBuilder<SyncWorker>().build()

        fun enqueue(context: Context) {
            val req = request()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                androidx.work.ExistingWorkPolicy.KEEP,
                req,
            )
        }
    }
}
