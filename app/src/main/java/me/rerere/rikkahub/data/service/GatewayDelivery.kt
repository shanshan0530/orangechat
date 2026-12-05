package me.rerere.rikkahub.data.service

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.*
import me.rerere.rikkahub.data.model.ExternalMemory
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

object GatewayDelivery {
    private fun enqueue(grant: String, id: String, item: JSONObject) {
        PairedGateway.edit(grant) { state ->
            val queue = state.getJSONObject("queue")
            if (!queue.has(id)) queue.put(id, item.put("queued_at", Instant.now().epochSecond))
        }
        schedule(grant, id)
    }

    private fun schedule(grant: String, id: String) {
        val work = OneTimeWorkRequestBuilder<GatewayDeliveryWorker>()
            .setInputData(workDataOf("grant" to grant, "event" to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(GlobalContext.get().get<Context>())
            .enqueueUniqueWork("gateway-$grant-$id", ExistingWorkPolicy.KEEP, work)
    }

    fun resume(grant: String) {
        if (grant.isEmpty()) return
        val queue = runCatching { PairedGateway.read(grant).getJSONObject("queue") }.getOrNull() ?: return
        queue.keys().forEach { id -> if (!queue.getJSONObject(id).has("error")) schedule(grant, id) }
    }

    fun cancelDevice(grant: String, eventsOnly: Boolean) {
        if (grant.isEmpty() || !PairedGateway.exists(grant)) return
        PairedGateway.edit(grant) { state ->
            val queue = state.getJSONObject("queue")
            for (id in queue.keys().asSequence().toList()) {
                val body = queue.getJSONObject(id).getJSONObject("body")
                if (!eventsOnly || body.getString("kind") != "snapshot") queue.remove(id)
            }
        }
    }

    fun report(grant: String, body: JSONObject) =
        enqueue(grant, body.getString("event_id"), JSONObject().put("body", body))

    fun withdraw(grant: String, messageId: String) {
        if (!PairedGateway.exists(grant) || "archive" !in PairedGateway.scopes(PairedGateway.read(grant))) return
        enqueue(grant, "withdraw-$messageId", JSONObject().put("withdraw", messageId))
    }

    fun archive(config: ExternalMemory, local: String, id: String, role: String, text: String, time: String) {
        // Look the text up again at delivery. Edits, branch changes and deletions cancel stale writes.
        enqueue(config.gatewayGrant, id, JSONObject().put("memory", config.id.toString())
            .put("local", local).put("role", role).put("digest", hash(text)).put("occurred_at", time))
    }

    private fun hash(text: String) = android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()), android.util.Base64.NO_WRAP)

    suspend fun deliver(grant: String, id: String, item: JSONObject): JSONObject? {
        if (item.has("withdraw")) {
            return PairedGateway.request(grant, PairedGateway.profile(grant) + "/messages/withdraw",
                JSONObject().put("client_message_id", item.getString("withdraw")))
        }
        val settings = GlobalContext.get().get<SettingsStore>().settingsFlowRaw.first()
        if (Instant.now().epochSecond - item.getLong("queued_at") > 7 * 86400L) return null
        if (item.has("body")) {
            val s = settings.systemToolsSetting
            if (s.deviceGrant != grant || !s.supabaseEnabled) return null
            val body = item.getJSONObject("body")
            if (body.getString("kind") != "snapshot" && !s.deviceEventTrackingEnabled) return null
            val fields = body.getJSONObject("payload")
            val context = GlobalContext.get().get<Context>()
            if (fields.keys().asSequence().any { !canReportField(context, s, it) }) return null
            return PairedGateway.request(grant, "/client/v1/device/reports", body)
        }
        val memory = settings.externalMemories.singleOrNull {
            it.id.toString() == item.getString("memory") && it.enabled && it.autoSaveMessages && it.gatewayGrant == grant
        } ?: return null
        val local = item.getString("local")
        val conv = GlobalContext.get().get<ConversationRepository>().getConversationById(Uuid.parse(local)) ?: return null
        val assistant = settings.getAssistantById(conv.assistantId) ?: return null
        if (memory.id !in assistant.externalMemoryIds) return null
        val message = conv.currentMessages.singleOrNull { it.id.toString() == id } ?: return null
        val role = item.getString("role")
        if (!message.role.name.equals(role, ignoreCase = true)) return null
        val model = settings.findModelById(message.modelId ?: assistant.chatModelId ?: settings.chatModelId) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        val address = when (provider) {
            is ProviderSetting.OpenAI -> provider.baseUrl
            is ProviderSetting.Google -> provider.baseUrl
            is ProviderSetting.Claude -> provider.baseUrl
        }
        if (sameGatewayOrigin(address, PairedGateway.read(grant).getString("origin"))) return null
        val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if (text.isBlank() || hash(text) != item.getString("digest")) return null
        val body = JSONObject().put("conversation_ref", PairedGateway.conversation(grant, local))
            .put("client_message_id", id).put("role", role).put("text", text).put("occurred_at", item.getString("occurred_at"))
        return PairedGateway.request(grant, PairedGateway.profile(grant) + "/messages", body)
    }
}

class GatewayDeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val grant = inputData.getString("grant") ?: return@withContext Result.failure()
        val id = inputData.getString("event") ?: return@withContext Result.failure()
        try {
            val item = PairedGateway.read(grant).getJSONObject("queue").optJSONObject(id) ?: return@withContext Result.success()
            if (item.has("error")) return@withContext Result.failure()
            val receipt = GatewayDelivery.deliver(grant, id, item)
            val expectedStatus = if (item.has("withdraw")) "withdrawn" else "committed"
            if (receipt != null && (receipt.optString("status") != expectedStatus || receipt.optString("receipt_id").isBlank()))
                return@withContext Result.retry()
            PairedGateway.edit(grant) { it.getJSONObject("queue").remove(id) }
            Result.success()
        } catch (e: FileNotFoundException) {
            Result.success() // Local grant was removed.
        } catch (e: GatewayStatus) {
            if (e.status == 429 || e.status >= 500) Result.retry()
            else {
                PairedGateway.edit(grant) { it.getJSONObject("queue").optJSONObject(id)?.put("error", e.status) }
                Result.failure()
            }
        } catch (e: IOException) { Result.retry() }
    }
}
