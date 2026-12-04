package me.rerere.rikkahub.ui.components.gateway

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.service.GatewayStatus
import me.rerere.rikkahub.data.service.PairedGateway

@Composable
fun GatewayPairing(kind: String, grant: String, onChange: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var address by remember { mutableStateOf("") }
    var pair by remember { mutableStateOf<PairedGateway.Pairing?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    Column {
        if (grant.isEmpty()) {
            OutlinedTextField(address, { address = it; pair = null }, enabled = !busy,
                singleLine = true, label = { Text("网关 HTTPS 地址") })
            pair?.let { pending ->
                Text("请核对并批准申请码 ${pending.code}")
                TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pending.origin + "/client/v1/login/start?manage=true")))
                }) { Text("前往网关批准") }
            }
            TextButton(enabled = !busy && address.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try {
                        val pending = pair
                        if (pending == null) pair = withContext(Dispatchers.IO) { PairedGateway.start(address, kind) }
                        else onChange(withContext(Dispatchers.IO) { PairedGateway.exchange(pending) })
                        status = ""
                    } catch (e: Exception) {
                        status = when ((e as? GatewayStatus)?.status) {
                            409 -> "等待网关批准"
                            401 -> { pair = null; "申请已过期，请重新配对" }
                            else -> "配对失败，请检查地址和网络"
                        }
                    } finally { busy = false }
                }
            }) { Text(if (pair == null) "申请配对" else "领取授权") }
        } else {
            Text("已绑定 · " + grant.take(8))
            TextButton(onClick = { PairedGateway.forget(grant); pair = null; onChange("") }) { Text("解除本机绑定") }
        }
        if (status.isNotEmpty()) Text(status)
    }
}
