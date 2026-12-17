package se.martin.hinna.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import se.martin.hinna.BuildConfig
import se.martin.hinna.container
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.theme.HinnaTheme

const val FEEDBACK_EMAIL = "hinna@evenbom.se"

private val categories = listOf("Idea", "Something's wrong", "Wrong boarding position", "Other")

private fun diagnostics(): Map<String, String> = mapOf(
    "app" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
    "android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
    "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FeedbackScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val c = ctx.container
    val scope = rememberCoroutineScope()
    var message by rememberSaveable { mutableStateOf("") }
    var replyTo by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var includeDetails by rememberSaveable { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var sent by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val board = HinnaTheme.board

    fun openEmailApp() {
        val body = buildString {
            append(message)
            if (includeDetails) {
                append("\n\n")
                diagnostics().forEach { (k, v) -> append("$k: $v\n") }
            }
        }
        val uri = Uri.parse("mailto:$FEEDBACK_EMAIL?subject=" + Uri.encode("Hinna: ${category ?: "Feedback"}") +
            "&body=" + Uri.encode(body))
        runCatching { ctx.startActivity(Intent(Intent.ACTION_SENDTO, uri)) }
            .onFailure { error = "No email app is installed. Write to $FEEDBACK_EMAIL from any device." }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TopAppBar(
            windowInsets = WindowInsets(0),
            title = { Text("Send feedback") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
        if (sent) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Feedback sent", style = MaterialTheme.typography.titleLarge)
                Text(if (replyTo.isNotBlank()) "Thanks. Replies go to $replyTo." else "Thanks. It goes straight to the person who builds Hinna.",
                    color = board.quiet)
                Button(onClick = onBack) { Text("Done") }
            }
            return@Column
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("What's it about?", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categories.forEach { cat ->
                    FilterChip(category == cat, { category = if (category == cat) null else cat }, label = { Text(cat) })
                }
            }
            OutlinedTextField(
                message, { message = it; error = null },
                label = { Text("Your message") },
                placeholder = { Text("What happened, or what would make Hinna better for you?") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
            )
            OutlinedTextField(
                replyTo, { replyTo = it; error = null },
                label = { Text("Your email (optional)") },
                supportingText = { Text("Only if you'd like an answer") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Include app and phone details")
                    Text("App version, Android version, phone model. No location.",
                        style = MaterialTheme.typography.bodySmall, color = board.quiet)
                }
                Switch(includeDetails, { includeDetails = it })
            }
            error?.let { ErrorBanner(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    enabled = !sending && message.trim().length >= 3,
                    onClick = {
                        sending = true; error = null
                        scope.launch {
                            runCatching {
                                c.backend.sendAppFeedback(message.trim(), replyTo.trim(), category,
                                    if (includeDetails) diagnostics() else emptyMap())
                            }.onSuccess { sent = true }
                                .onFailure { error = "${it.message ?: "Couldn't send"}. You can send it with your email app instead." }
                            sending = false
                        }
                    },
                ) { Text(if (sending) "Sending…" else "Send feedback") }
                if (error != null) OutlinedButton(onClick = ::openEmailApp) { Text("Use email app") }
            }
            Text("Feedback goes to $FEEDBACK_EMAIL.", style = MaterialTheme.typography.bodySmall, color = board.quiet)
        }
    }
}
