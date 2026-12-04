package me.rerere.rikkahub.data.service

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

class GatewayStatus(val status: Int) : IOException("网关响应 HTTP $status")

/** Each grant has its own encrypted, non-backup file. Exported settings contain only its ID. */
object PairedGateway {
    private const val alias = "orangechat.client-grants.v1"
    private val context get() = GlobalContext.get().get<Context>()
    private fun file(id: String) = AtomicFile(File(context.noBackupFilesDir, "client-" + UUID.fromString(id)))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
    }

    @Synchronized fun read(id: String): JSONObject {
        val bytes = file(id).readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }

    @Synchronized private fun save(id: String, state: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(state.toString().toByteArray(Charsets.UTF_8))
        val target = file(id)
        val stream = target.startWrite()
        try { stream.write(bytes); target.finishWrite(stream) }
        catch (e: Exception) { target.failWrite(stream); throw e }
    }

    fun exists(id: String) = runCatching { file(id).baseFile.exists() }.getOrDefault(false)

    @Synchronized fun forget(id: String) { if (id.isNotEmpty()) file(id).delete() }

    @Synchronized fun edit(id: String, fn: (JSONObject) -> Unit) {
        val state = read(id)
        fn(state)
        save(id, state)
    }

    private fun url64(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun origin(input: String): String {
        val uri = URI(input.trim())
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
            uri.rawPath.orEmpty() in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null)
        return "https://" + uri.rawAuthority
    }

    private fun post(origin: String, path: String, body: JSONObject, access: String? = null): JSONObject {
        val conn = URI(origin + path).toURL().openConnection() as HttpsURLConnection
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (access != null) conn.setRequestProperty("Authorization", "Bearer $access")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..201) throw GatewayStatus(conn.responseCode)
            conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { conn.disconnect() }
    }

    class Pairing(val origin: String, val code: String, val kind: String, internal val handle: String, internal val verifier: String)

    fun start(input: String, kind: String): Pairing {
        val origin = origin(input)
        val verifier = url64(ByteArray(32).also(SecureRandom()::nextBytes))
        val challenge = url64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val result = post(origin, "/client/v1/pairings", JSONObject().put("kind", kind).put("challenge", challenge))
        return Pairing(origin, result.getString("user_code"), kind, result.getString("handle"), verifier)
    }

    @Synchronized fun exchange(pair: Pairing): String {
        val result = post(pair.origin, "/client/v1/pairings/exchange",
            JSONObject().put("handle", pair.handle).put("verifier", pair.verifier))
        val id = result.getString("grant_id")
        result.put("origin", pair.origin).put("kind", pair.kind)
        result.put("queue", JSONObject())
        save(id, result)
        return id
    }

    fun scopes(state: JSONObject): Set<String> = state.getJSONArray("scopes").let { list ->
        (0 until list.length()).map(list::getString).toSet()
    }

    @Synchronized fun request(id: String, path: String, body: JSONObject): JSONObject {
        val state = read(id)
        val origin = state.getString("origin")
        try { return post(origin, path, body, state.getString("access_token")) }
        catch (e: GatewayStatus) { if (e.status != 401) throw e }
        val tokens = post(origin, "/client/v1/token/refresh", JSONObject().put("refresh_token", state.getString("refresh_token")))
        for (field in listOf("access_token", "refresh_token")) state.put(field, tokens.getString(field))
        save(id, state)
        return post(origin, path, body, state.getString("access_token"))
    }

    fun profile(id: String) = "/client/v1/orange/" + UUID.fromString(read(id).getString("profile_id"))

    fun conversation(id: String, local: String): String {
        val known = read(id).optJSONObject("conversations")?.optString(local)
        if (!known.isNullOrEmpty()) return known
        val ref = request(id, profile(id) + "/conversations", JSONObject().put("local_id", local)).getString("conversation_ref")
        edit(id) { state ->
            val refs = state.optJSONObject("conversations") ?: JSONObject()
            state.put("conversations", refs.put(local, ref))
        }
        return ref
    }
}
