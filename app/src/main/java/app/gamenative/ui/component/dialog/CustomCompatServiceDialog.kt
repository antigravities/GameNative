package app.gamenative.ui.component.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.ui.component.NoExtractOutlinedTextField
import app.gamenative.ui.component.RingTextButton
import app.gamenative.ui.component.ringSelectable
import app.gamenative.ui.theme.DialogDefaultFocus
import app.gamenative.ui.theme.MenuColorScope
import app.gamenative.ui.theme.PluviaTheme
import app.gamenative.ui.theme.ThemedAlertDialog
import app.gamenative.ui.util.DialogSound
import app.gamenative.utils.BestConfigService
import app.gamenative.utils.CustomCompatService
import kotlinx.coroutines.launch

/** Picks the custom compatibility service and the device whose reports supply known configs. */
@Composable
fun CustomCompatServiceDialog(
    open: Boolean,
    onDismiss: () -> Unit,
) {
    if (!open) return
    DialogSound()
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(PrefManager.customCompatServiceUrl) }
    var apiKey by remember { mutableStateOf(PrefManager.customCompatApiKey) }
    var selectedId by remember { mutableIntStateOf(PrefManager.customCompatDeviceId) }
    var devices by remember { mutableStateOf<List<CustomCompatService.Device>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }

    fun load() {
        val base = CustomCompatService.normalizeBase(url)
        if (base.isEmpty()) return
        loading = true
        error = false
        scope.launch {
            val result = CustomCompatService.fetchDevices(base)
            devices = result
            error = result == null
            loading = false
        }
    }

    // Show the saved device list straight away when a service is already set
    LaunchedEffect(Unit) { if (url.isNotBlank()) load() }

    fun save(newUrl: String, device: CustomCompatService.Device?, newApiKey: String) {
        PrefManager.customCompatServiceUrl = newUrl
        PrefManager.customCompatApiKey = newApiKey.trim()
        PrefManager.customCompatDeviceId = device?.id ?: 0
        PrefManager.customCompatDeviceLabel = device?.label.orEmpty()
        CustomCompatService.clearCaches()
        BestConfigService.clearCache()
        onDismiss()
    }

    MenuColorScope {
        ThemedAlertDialog(
            onDismissRequest = onDismiss,
            containerColor = PluviaTheme.dialogContainerColor,
            titleContentColor = PluviaTheme.dialogTitleColor,
            textContentColor = PluviaTheme.dialogTextColor,
            properties = DialogProperties(dismissOnClickOutside = false),
            defaultFocus = DialogDefaultFocus.None,
            title = { Text(stringResource(R.string.custom_compat_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.custom_compat_description), style = MaterialTheme.typography.bodyMedium)
                    NoExtractOutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            devices = null
                            error = false
                        },
                        label = { Text(stringResource(R.string.custom_compat_url_label)) },
                        placeholder = { Text("https://example.com/") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                        showKeyboardOnFocus = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    NoExtractOutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text(stringResource(R.string.custom_compat_api_key_label)) },
                        supportingText = { Text(stringResource(R.string.custom_compat_api_key_hint)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        showKeyboardOnFocus = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RingTextButton(enabled = url.isNotBlank() && !loading, onClick = ::load) {
                            Text(stringResource(R.string.custom_compat_load_devices))
                        }
                        if (loading) CircularProgressIndicator(modifier = Modifier.padding(start = 8.dp).heightIn(max = 24.dp))
                    }
                    if (error) {
                        Text(
                            stringResource(R.string.custom_compat_load_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    devices?.let { list ->
                        if (list.isEmpty()) {
                            Text(stringResource(R.string.custom_compat_no_devices), style = MaterialTheme.typography.bodySmall)
                        }
                        Column(Modifier.selectableGroup()) {
                            list.forEach { device ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .ringSelectable(
                                            selected = device.id == selectedId,
                                            role = Role.RadioButton,
                                            onClick = { selectedId = device.id },
                                        )
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = device.id == selectedId, onClick = null)
                                    Column(Modifier.padding(start = 12.dp)) {
                                        Text(device.label, style = MaterialTheme.typography.bodyLarge)
                                        if (device.gpu.isNotBlank()) {
                                            Text(device.gpu, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                val selected = devices?.firstOrNull { it.id == selectedId }
                RingTextButton(
                    enabled = selected != null && url.isNotBlank(),
                    onClick = { save(CustomCompatService.normalizeBase(url), selected, apiKey) },
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                Row {
                    RingTextButton(onClick = { save("", null, "") }) { Text(stringResource(R.string.custom_compat_clear)) }
                    RingTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
}
