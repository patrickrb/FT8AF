package radio.ks3ckc.ft8af.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.MainViewModel
import com.k1af.ft8af.R
import com.k1af.ft8af.log.ThirdPartyService
import com.k1af.ft8af.log.WrlApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import radio.ks3ckc.ft8af.theme.*
import radio.ks3ckc.ft8af.ui.components.CredentialFieldRole
import radio.ks3ckc.ft8af.ui.components.GlassCard
import radio.ks3ckc.ft8af.ui.components.SettingsRow
import radio.ks3ckc.ft8af.ui.components.autofill
import radio.ks3ckc.ft8af.weblog.WebLog

/**
 * Logging & awards settings: SWL logging, PSKReporter, QRZ.com logging + profile
 * lookup credentials, Cloudlog integration, and World Radio League logging.
 */
@Composable
fun LoggingSettings(
    mainViewModel: MainViewModel,
    onBack: () -> Unit,
) {
    var saveSWLMessage by remember { mutableStateOf(GeneralVariables.saveSWLMessage) }
    var saveSWL_QSO by remember { mutableStateOf(GeneralVariables.saveSWL_QSO) }
    var enablePskReporter by remember { mutableStateOf(GeneralVariables.enablePskReporter) }
    var enableAdifExport by remember { mutableStateOf(GeneralVariables.enableAdifExport) }
    var enableQRZ by remember { mutableStateOf(GeneralVariables.enableQRZ) }
    var enableCloudlog by remember { mutableStateOf(GeneralVariables.enableCloudlog) }
    var enableWRL by remember { mutableStateOf(GeneralVariables.enableWRL) }
    var wrlApiKey by remember { mutableStateOf(GeneralVariables.wrlApiKey.orEmpty()) }
    var qrzXmlUser by remember { mutableStateOf(GeneralVariables.qrzXmlUsername.orEmpty()) }
    var qrzXmlPass by remember { mutableStateOf(GeneralVariables.qrzXmlPassword.orEmpty()) }
    var qrzApiKey by remember { mutableStateOf(GeneralVariables.qrzApiKey.orEmpty()) }
    var cloudlogAddress by remember { mutableStateOf(GeneralVariables.cloudlogServerAddress.orEmpty()) }
    var cloudlogDownloadQsos by remember { mutableStateOf(GeneralVariables.cloudlogDownloadQsos) }
    // Whether the server can list its QSOs, which the download needs (issue #965): null
    // until known. Re-checked when Cloudlog is switched on or its settings are saved.
    var cloudlogCanList by remember { mutableStateOf<Boolean?>(null) }
    var cloudlogSettingsVersion by remember { mutableStateOf(0) }
    LaunchedEffect(enableCloudlog, cloudlogSettingsVersion) {
        cloudlogCanList = null
        if (enableCloudlog) {
            cloudlogCanList = withContext(Dispatchers.IO) {
                try {
                    ThirdPartyService.cloudlogCanListQsos()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    // WSJT-X UDP interface (GridTracker / JTAlert / N1MM / Log4OM interop).
    var udpEnabled by remember { mutableStateOf(GeneralVariables.udpEnabled) }
    var udpAccept by remember { mutableStateOf(GeneralVariables.udpAcceptRequests) }
    var udpHost by remember { mutableStateOf(GeneralVariables.udpHost) }
    var udpPort by remember { mutableStateOf(GeneralVariables.udpPort) }

    var showQrzLogbook by remember { mutableStateOf(false) }
    var showQrzCreds by remember { mutableStateOf(false) }
    var showCloudlog by remember { mutableStateOf(false) }
    var showWrl by remember { mutableStateOf(false) }
    var showUdp by remember { mutableStateOf(false) }

    // -- WSJT-X UDP server address dialog --
    if (showUdp) {
        WsjtxUdpDialog(
            initialHost = udpHost,
            initialPort = udpPort,
            onDismiss = { showUdp = false },
            onSave = { host, port ->
                udpHost = host
                udpPort = port
                GeneralVariables.udpHost = host
                GeneralVariables.udpPort = port
                mainViewModel.databaseOpr.writeConfig("udp_host", host, null)
                mainViewModel.databaseOpr.writeConfig("udp_port", port.toString(), null)
                radio.ks3ckc.ft8af.wsjtx.WsjtxUdpService.reload()
                showUdp = false
            },
        )
    }

    // -- QRZ Logbook API Key Dialog (upload credential) --
    if (showQrzLogbook) {
        QrzLogbookDialog(
            initialApiKey = qrzApiKey,
            onDismiss = { showQrzLogbook = false },
            onSave = { key ->
                qrzApiKey = key
                GeneralVariables.qrzApiKey = key
                mainViewModel.databaseOpr.writeConfig("qrzApiKey", key, null)
                showQrzLogbook = false
            },
        )
    }

    // -- QRZ Credentials Dialog --
    if (showQrzCreds) {
        QrzCredsDialog(
            initialUsername = qrzXmlUser,
            initialPassword = qrzXmlPass,
            onDismiss = { showQrzCreds = false },
            onSave = { user, pass ->
                qrzXmlUser = user
                qrzXmlPass = pass
                GeneralVariables.qrzXmlUsername = user
                GeneralVariables.qrzXmlPassword = pass
                mainViewModel.databaseOpr.writeConfig("qrzXmlUsername", user, null)
                mainViewModel.databaseOpr.writeConfig("qrzXmlPassword", pass, null)
                // Drop cached lookups so retries don't return stale nulls
                // from earlier failed attempts.
                radio.ks3ckc.ft8af.qrz.QrzXmlClient.clearCache()
                radio.ks3ckc.ft8af.qrz.QrzWebClient.clearCache()
                showQrzCreds = false
            },
        )
    }

    // -- Cloudlog Settings Dialog --
    if (showCloudlog) {
        CloudlogSettingsDialog(
            initialAddress = GeneralVariables.cloudlogServerAddress.orEmpty(),
            initialApiKey = GeneralVariables.cloudlogApiKey.orEmpty(),
            initialStationId = GeneralVariables.cloudlogStationID.orEmpty(),
            onDismiss = { showCloudlog = false },
            onSave = { address, apiKey, stationId ->
                GeneralVariables.cloudlogServerAddress = address
                GeneralVariables.cloudlogApiKey = apiKey
                GeneralVariables.cloudlogStationID = stationId
                cloudlogAddress = address
                cloudlogSettingsVersion++
                mainViewModel.databaseOpr.writeConfig("cloudlogServerAddress", address, null)
                mainViewModel.databaseOpr.writeConfig("cloudlogApiKey", apiKey, null)
                mainViewModel.databaseOpr.writeConfig("cloudlogStationID", stationId, null)
                showCloudlog = false
            },
        )
    }

    // -- World Radio League Dialog --
    if (showWrl) {
        WrlSettingsDialog(
            initialApiKey = GeneralVariables.wrlApiKey.orEmpty(),
            initialLogbookId = GeneralVariables.wrlLogbookId.orEmpty(),
            onDismiss = { showWrl = false },
            onSave = { apiKey, logbookId ->
                GeneralVariables.wrlApiKey = apiKey
                GeneralVariables.wrlLogbookId = logbookId
                wrlApiKey = apiKey
                mainViewModel.databaseOpr.writeConfig("wrlApiKey", apiKey, null)
                mainViewModel.databaseOpr.writeConfig("wrlLogbookId", logbookId, null)
                showWrl = false
            },
        )
    }

    SettingsDetailScaffold(
        title = stringResource(R.string.settings_cat_logging),
        onBack = onBack,
    ) {
        SettingsSection(title = stringResource(R.string.settings_section_logging_awards)) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SettingsRow(
                        label = stringResource(R.string.settings_save_swl_decodes),
                        description = stringResource(R.string.settings_save_swl_decodes_desc),
                        toggle = saveSWLMessage,
                        onToggleChange = { checked ->
                            saveSWLMessage = checked
                            GeneralVariables.saveSWLMessage = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "saveSWL", if (checked) "1" else "0", null,
                            )
                        },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_save_swl_qsos),
                        description = stringResource(R.string.settings_save_swl_qsos_desc),
                        toggle = saveSWL_QSO,
                        onToggleChange = { checked ->
                            saveSWL_QSO = checked
                            GeneralVariables.saveSWL_QSO = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "saveSWLQSO", if (checked) "1" else "0", null,
                            )
                        },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_pskreporter),
                        description = stringResource(R.string.settings_pskreporter_desc),
                        toggle = enablePskReporter,
                        onToggleChange = { checked ->
                            enablePskReporter = checked
                            GeneralVariables.enablePskReporter = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "enablePskReporter", if (checked) "1" else "0", null,
                            )
                        },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_adif_export),
                        description = stringResource(R.string.settings_adif_export_desc),
                        toggle = enableAdifExport,
                        onToggleChange = { checked ->
                            enableAdifExport = checked
                            GeneralVariables.enableAdifExport = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "enableAdifExport", if (checked) "1" else "0", null,
                            )
                        },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_qrz_com),
                        description = stringResource(R.string.settings_qrz_com_desc),
                        value = if (qrzApiKey.isNotEmpty()) {
                            stringResource(R.string.common_configured)
                        } else {
                            stringResource(R.string.common_not_configured)
                        },
                        toggle = enableQRZ,
                        onToggleChange = { checked ->
                            enableQRZ = checked
                            GeneralVariables.enableQRZ = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "enableQRZ", if (checked) "1" else "0", null,
                            )
                        },
                        showChevron = true,
                        onClick = { showQrzLogbook = true },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_qrz_profile_lookup),
                        description = stringResource(R.string.settings_qrz_profile_lookup_desc),
                        value = if (qrzXmlUser.isNotEmpty() && qrzXmlPass.isNotEmpty()) {
                            qrzXmlUser
                        } else {
                            stringResource(R.string.common_not_configured)
                        },
                        showChevron = true,
                        onClick = { showQrzCreds = true },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_cloudlog),
                        description = stringResource(R.string.settings_cloudlog_desc),
                        value = cloudlogAddress.ifEmpty { stringResource(R.string.common_not_configured) },
                        toggle = enableCloudlog,
                        onToggleChange = { checked ->
                            enableCloudlog = checked
                            GeneralVariables.enableCloudlog = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "enableCloudlog", if (checked) "1" else "0", null,
                            )
                        },
                        showChevron = true,
                        onClick = { showCloudlog = true },
                    )
                    if (enableCloudlog) {
                        SectionDivider()
                        SettingsRow(
                            label = stringResource(R.string.settings_cloudlog_download),
                            description = if (cloudlogDownloadUnsupported(cloudlogCanList)) {
                                stringResource(R.string.settings_cloudlog_download_unsupported)
                            } else {
                                stringResource(R.string.settings_cloudlog_download_desc)
                            },
                            toggle = cloudlogDownloadQsos,
                            onToggleChange = { checked ->
                                cloudlogDownloadQsos = checked
                                GeneralVariables.cloudlogDownloadQsos = checked
                                mainViewModel.databaseOpr.writeConfig(
                                    "cloudlogDownloadQsos", if (checked) "1" else "0", null,
                                )
                            },
                            enabled = cloudlogDownloadToggleEnabled(cloudlogCanList, cloudlogDownloadQsos),
                        )
                    }
                    SectionDivider()
                    SettingsRow(
                        label = stringResource(R.string.settings_wrl),
                        description = stringResource(R.string.settings_wrl_desc),
                        value = if (wrlApiKey.isNotEmpty()) {
                            stringResource(R.string.common_configured)
                        } else {
                            stringResource(R.string.common_not_configured)
                        },
                        toggle = enableWRL,
                        onToggleChange = { checked ->
                            enableWRL = checked
                            GeneralVariables.enableWRL = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "enableWRL", if (checked) "1" else "0", null,
                            )
                        },
                        showChevron = true,
                        onClick = { showWrl = true },
                    )
                }
            }
        }

        WebLogSection(mainViewModel)

        SettingsSection(title = "WSJT-X UDP") {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SettingsRow(
                        label = "Enable UDP broadcast",
                        description = "Broadcast decodes, status and logged QSOs to companion apps " +
                            "(GridTracker, JTAlert, N1MM, Log4OM).",
                        toggle = udpEnabled,
                        onToggleChange = { checked ->
                            udpEnabled = checked
                            GeneralVariables.udpEnabled = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "udp_enabled", if (checked) "1" else "0", null,
                            )
                            radio.ks3ckc.ft8af.wsjtx.WsjtxUdpService.reload()
                        },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = "Server address",
                        description = "Destination host and port for outgoing datagrams.",
                        value = "$udpHost:$udpPort",
                        showChevron = true,
                        onClick = { showUdp = true },
                    )
                    SectionDivider()
                    SettingsRow(
                        label = "Accept UDP requests",
                        description = "Let companion apps reply to a call, halt TX, or send free text.",
                        toggle = udpAccept,
                        onToggleChange = { checked ->
                            udpAccept = checked
                            GeneralVariables.udpAcceptRequests = checked
                            mainViewModel.databaseOpr.writeConfig(
                                "udp_accept_requests", if (checked) "1" else "0", null,
                            )
                            radio.ks3ckc.ft8af.wsjtx.WsjtxUdpService.reload()
                        },
                    )
                }
            }
        }
    }
}

/** The switch for the web log and, while it runs, where to open it and the code it asks for. */
@Composable
private fun WebLogSection(mainViewModel: MainViewModel) {
    var enabled by remember { mutableStateOf(GeneralVariables.enableWebLog) }
    val state by mainViewModel.webLog.state.collectAsState()
    // The phone may join or leave a network while this is open.
    val address by produceState<String?>(null, enabled) {
        while (enabled) {
            value = withContext(Dispatchers.IO) { WebLog.address() }
            delay(3_000)
        }
    }
    SettingsSection(title = stringResource(R.string.web_log_title)) {
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsRow(
                    label = stringResource(R.string.web_log_switch),
                    description = stringResource(R.string.web_log_switch_desc),
                    toggle = enabled,
                    onToggleChange = { checked ->
                        enabled = checked
                        GeneralVariables.enableWebLog = checked
                        mainViewModel.databaseOpr.writeConfig("enableWebLog", if (checked) "1" else "0", null)
                        mainViewModel.webLog.apply()
                    },
                )
                when (val now = state) {
                    WebLog.State.Off -> Unit
                    WebLog.State.Failed -> {
                        SectionDivider()
                        SettingsRow(label = stringResource(R.string.web_log_failed))
                    }
                    is WebLog.State.On -> {
                        SectionDivider()
                        SettingsRow(
                            label = stringResource(R.string.web_log_address),
                            description = address ?: stringResource(R.string.web_log_no_network),
                        )
                        SectionDivider()
                        SettingsRow(
                            label = stringResource(R.string.web_log_code),
                            value = now.code,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dialog for the WSJT-X UDP server address (host + port). Mirrors the other
 * connection dialogs in this screen; validation keeps the port in 1..65535.
 */
@Composable
private fun WsjtxUdpDialog(
    initialHost: String,
    initialPort: Int,
    onDismiss: () -> Unit,
    onSave: (host: String, port: Int) -> Unit,
) {
    var host by remember { mutableStateOf(initialHost) }
    var portText by remember { mutableStateOf(initialPort.toString()) }
    val port = portText.toIntOrNull()
    val valid = host.isNotBlank() && port != null && port in 1..65535

    Dialog(onDismissRequest = onDismiss) {
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "WSJT-X UDP server",
                    style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = { Text("Host") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = { if (valid) onSave(host.trim(), port!!) },
                        enabled = valid,
                    ) { Text("Save") }
                }
            }
        }
    }
}

/**
 * Dialog for configuring Cloudlog server address, API key, and station ID.
 * Includes a Test Connection button that calls [ThirdPartyService.CheckCloudlogConnection].
 */
@Composable
private fun CloudlogSettingsDialog(
    initialAddress: String,
    initialApiKey: String,
    initialStationId: String,
    onDismiss: () -> Unit,
    onSave: (address: String, apiKey: String, stationId: String) -> Unit,
) {
    var addressInput by remember { mutableStateOf(TextFieldValue(initialAddress)) }
    var apiKeyInput by remember { mutableStateOf(TextFieldValue(initialApiKey)) }
    var stationIdInput by remember { mutableStateOf(TextFieldValue(initialStationId)) }
    // A value saved before #926 may be a callsign or name; flag it and block Save until fixed.
    val stationIdValid = isValidStationLocationId(stationIdInput.text)

    // Test connection state: null = idle, true = pass, false = fail
    var testResult by remember { mutableStateOf<Boolean?>(null) }
    var testDetail by remember { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Station picker state
    var stationList by remember { mutableStateOf<List<ThirdPartyService.StationProfile>>(emptyList()) }
    var isFetchingStations by remember { mutableStateOf(false) }
    var manualStationEntry by remember { mutableStateOf(false) }
    var showStationPicker by remember { mutableStateOf(false) }

    // Auto-fetch stations on dialog open if credentials are present
    LaunchedEffect(Unit) {
        val addr = initialAddress.trim()
        val key = initialApiKey.trim()
        if (addr.isNotBlank() && key.isNotBlank()) {
            isFetchingStations = true
            val result = withContext(Dispatchers.IO) {
                ThirdPartyService.FetchCloudlogStations(addr, key)
            }
            stationList = result
            isFetchingStations = false
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        cursorColor = Accent,
        focusedBorderColor = Accent,
        unfocusedBorderColor = BorderStrong,
        focusedLabelColor = Accent,
        unfocusedLabelColor = TextMuted,
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BgSurface2)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_logging_server),
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )

            Text(
                text = stringResource(R.string.settings_logging_server_desc),
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )

            OutlinedTextField(
                value = addressInput,
                onValueChange = {
                    addressInput = it
                    testResult = null
                    stationList = emptyList()
                },
                label = { Text(stringResource(R.string.settings_server_address)) },
                placeholder = { Text("https://log.example.com/", color = TextFaint) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = {
                    apiKeyInput = it
                    testResult = null
                    stationList = emptyList()
                },
                label = { Text(stringResource(R.string.settings_api_key)) },
                placeholder = { Text(stringResource(R.string.settings_api_key_hint), color = TextFaint) },
                singleLine = true,
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                modifier = Modifier.fillMaxWidth(),
            )

            // Station ID: picker when stations are loaded, manual entry otherwise
            if (isFetchingStations) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(16.dp).height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                    Text(
                        text = stringResource(R.string.settings_loading_stations),
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                }
            } else if (stationList.isNotEmpty() && !manualStationEntry) {
                // Picker mode: show selected station as a clickable read-only field
                val selectedLabel = stationList
                    .firstOrNull { it.stationId == stationIdInput.text }
                    ?.displayLabel()
                    ?: stationIdInput.text.ifBlank { stringResource(R.string.settings_select_a_station) }

                Column {
                    Text(
                        text = stringResource(R.string.settings_station_id),
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = selectedLabel,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .background(BgSurface3)
                            .clickable { showStationPicker = true }
                            .padding(12.dp),
                    )
                    if (!stationIdValid) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_station_id_invalid),
                            color = StatusBad,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_enter_manually),
                        color = Accent,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { manualStationEntry = true },
                    )
                }
            } else {
                // Manual entry mode
                OutlinedTextField(
                    value = stationIdInput,
                    onValueChange = { stationIdInput = filterStationLocationIdInput(stationIdInput, it) },
                    label = { Text(stringResource(R.string.settings_station_id)) },
                    placeholder = { Text(stringResource(R.string.settings_station_id_hint), color = TextFaint) },
                    isError = !stationIdValid,
                    supportingText = if (stationIdValid) {
                        null
                    } else {
                        { Text(stringResource(R.string.settings_station_id_invalid)) }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = fieldColors,
                    textStyle = TextStyle(fontSize = 14.sp),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (stationList.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_choose_from_server),
                        color = Accent,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { manualStationEntry = false },
                    )
                }
            }

            // Test Connection button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    onClick = {
                        // Write current input values to GeneralVariables so the test uses them.
                        // Trimmed: a pasted trailing newline used to reach the URL builder
                        // here while the station fetch below trimmed — two different fates
                        // for the same field (#756).
                        GeneralVariables.cloudlogServerAddress = addressInput.text.trim()
                        GeneralVariables.cloudlogApiKey = apiKeyInput.text.trim()
                        GeneralVariables.cloudlogStationID = stationIdInput.text.trim()
                        isTesting = true
                        testResult = null
                        testDetail = null
                        scope.launch {
                            val check = withContext(Dispatchers.IO) {
                                ThirdPartyService.checkCloudlogConnection()
                            }
                            val result = check.ok
                            testResult = result
                            testDetail = check.detail
                            isTesting = false
                            // On success, also fetch station profiles
                            if (result) {
                                isFetchingStations = true
                                val stations = withContext(Dispatchers.IO) {
                                    ThirdPartyService.FetchCloudlogStations(
                                        addressInput.text.trim(),
                                        apiKeyInput.text.trim(),
                                    )
                                }
                                stationList = stations
                                isFetchingStations = false
                            }
                        }
                    },
                    enabled = !isTesting,
                ) {
                    Text(
                        text = stringResource(R.string.common_test_connection),
                        color = if (isTesting) TextFaint else Accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .width(16.dp)
                            .height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                }
                if (testResult != null) {
                    Text(
                        text = if (testResult == true) stringResource(R.string.common_pass)
                        else stringResource(R.string.common_fail),
                        color = if (testResult == true) StatusConfirmed else StatusBad,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
            }
            // Why it failed — HTTP status, host unreachable, key rejected… (#756). Technical
            // by design: it is the same line that lands in debug.log, so a bug report and
            // the screen say the same thing.
            val detail = testDetail
            if (testResult == false && !detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = StatusBad,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // A passing test says nothing about the Station ID, and Wavelog rejects every
            // QSO whose station isn't the key owner's. Once the server has answered, warn
            // when the entered ID is blank (certain failure) or not in the list it returned
            // for this key (advisory: the list can be scoped to the active logbook).
            val serverAnswered = testResult == true || stationList.isNotEmpty()
            val stationWarning = stationIdWarning(checkStationId(stationIdInput.text, stationList))
            if (serverAnswered && stationWarning != null) {
                Text(
                    text = stringResource(stationWarning.messageRes, stationIdInput.text.trim()),
                    color = if (stationWarning.advisory) StatusWarn else StatusBad,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel), color = TextMuted)
                }
                TextButton(
                    onClick = {
                        onSave(
                            addressInput.text.trim(),
                            apiKeyInput.text.trim(),
                            stationIdInput.text.trim(),
                        )
                    },
                    enabled = stationIdValid,
                ) {
                    Text(
                        stringResource(R.string.action_save),
                        color = if (stationIdValid) Accent else TextFaint,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    // Station picker dialog
    if (showStationPicker && stationList.isNotEmpty()) {
        val items = stationList.map { it.displayLabel() }
        val selectedIdx = stationList.indexOfFirst { it.stationId == stationIdInput.text }
        ListPickerDialog(
            title = stringResource(R.string.settings_station_profile),
            items = items,
            selectedIndex = selectedIdx.coerceAtLeast(0),
            onDismiss = { showStationPicker = false },
            onSelect = { index ->
                stationIdInput = TextFieldValue(stationList[index].stationId)
                showStationPicker = false
            },
        )
    }
}

/**
 * Cloudlog/Wavelog Station Location ID (`station_profile_id`): a whole number >= 0, or blank
 * while not set yet. A callsign or station name here makes every upload fail ("0 accepted", #926).
 */
internal fun isValidStationLocationId(id: String): Boolean = id.trim().all { it in '0'..'9' }

/** Strips everything but ASCII digits; `Char.isDigit` would also let through non-ASCII digits. */
internal fun filterStationLocationId(input: String): String = input.filter { it in '0'..'9' }

/**
 * True when an edit to an invalid saved value (e.g. a callsign stored before #926) should drop the
 * old text. Stripping "K1AF" to "1" would quietly point uploads at another station location.
 */
internal fun shouldClearStationLocationId(previous: String, edited: String): Boolean =
    edited != previous && !isValidStationLocationId(previous) && !isValidStationLocationId(edited)

/**
 * The text an edit put in, found by trimming what [previous] and [edited] share at both ends:
 * "3" for "K1AF" -> "K1AF3", the whole paste for a select-all paste, "" for a backspace.
 */
internal fun insertedText(previous: String, edited: String): String {
    var start = 0
    while (start < previous.length && start < edited.length && previous[start] == edited[start]) start++
    var end = 0
    while (end < previous.length - start && end < edited.length - start &&
        previous[previous.length - 1 - end] == edited[edited.length - 1 - end]
    ) {
        end++
    }
    return edited.substring(start, edited.length - end)
}

/**
 * [filterStationLocationId] for one edit. An invalid saved value is dropped instead of salvaged,
 * but digits the user just typed or pasted are kept, the same as in an empty field. Unchanged text
 * (e.g. a restored view firing its watcher) is left alone, never stripped.
 */
internal fun cleanStationLocationIdEdit(previous: String, edited: String): String = when {
    edited == previous -> edited
    shouldClearStationLocationId(previous, edited) -> filterStationLocationId(insertedText(previous, edited))
    else -> filterStationLocationId(edited)
}

/**
 * [cleanStationLocationIdEdit] for the manual-entry field, keeping the cursor after the same
 * digit it followed, so a paste like "ID 12" lands as "12" with the cursor at the end.
 */
internal fun filterStationLocationIdInput(previous: TextFieldValue, value: TextFieldValue): TextFieldValue {
    if (value.text == previous.text) return value
    val cleaned = cleanStationLocationIdEdit(previous.text, value.text)
    if (cleaned == value.text) return value
    val cursor = if (shouldClearStationLocationId(previous.text, value.text)) {
        cleaned.length
    } else {
        filterStationLocationId(value.text.take(value.selection.end)).length
    }
    return TextFieldValue(cleaned, TextRange(cursor))
}

/**
 * Whether to grey out "Download QSOs from Wavelog when syncing": only once the server is known
 * to have no QSO listing (plain Cloudlog). While unknown (offline, still checking) it stays
 * usable, since a sync against such a server just skips the download.
 */
internal fun cloudlogDownloadUnsupported(canList: Boolean?): Boolean = canList == false

/**
 * Whether the toggle can be changed. Greyed out on a server with no QSO listing, except while
 * it is still on (switched on before the check finished, or before the server changed), so it
 * can always be turned off.
 */
internal fun cloudlogDownloadToggleEnabled(canList: Boolean?, on: Boolean): Boolean =
    on || !cloudlogDownloadUnsupported(canList)

/** Label for the chosen WRL logbook. A blank id is the account default; an id no longer listed shows raw. */
internal fun wrlLogbookSelectionLabel(
    logbooks: List<ThirdPartyService.StationProfile>,
    selectedId: String,
    defaultLabel: String,
): String {
    if (selectedId.isBlank()) return defaultLabel
    return logbooks.firstOrNull { it.stationId == selectedId }?.let { WrlApi.logbookLabel(it) }
        ?: selectedId
}

/** WRL logbook picker rows: the account default first (sends no logbookId), then each logbook. */
internal fun wrlLogbookPickerItems(
    logbooks: List<ThirdPartyService.StationProfile>,
    defaultLabel: String,
): List<String> = listOf(defaultLabel) + logbooks.map { WrlApi.logbookLabel(it) }

/** Picker row for [selectedId]: 0 (the default row) when blank or no longer listed. */
internal fun wrlLogbookPickerIndex(
    logbooks: List<ThirdPartyService.StationProfile>,
    selectedId: String,
): Int {
    if (selectedId.isBlank()) return 0
    val i = logbooks.indexOfFirst { it.stationId == selectedId }
    return if (i < 0) 0 else i + 1
}

/** Logbook id for a picker row; row 0 (the default) is the empty id. */
internal fun wrlLogbookIdAt(logbooks: List<ThirdPartyService.StationProfile>, index: Int): String =
    if (index <= 0) "" else logbooks.getOrNull(index - 1)?.stationId.orEmpty()

/**
 * With no logbook chosen and exactly one on the account, choose it. WRL does not route a
 * contact to a lone logbook by itself: live, a contact without logbookId fails with 500
 * "Could not determine the destination logbook" unless a default was set on the website.
 */
internal fun wrlAutoSelectLogbook(
    logbooks: List<ThirdPartyService.StationProfile>,
    selectedId: String,
): String = if (selectedId.isBlank() && logbooks.size == 1) logbooks[0].stationId else selectedId

/**
 * Whether to offer "Create logbook": a key is entered and its account is *known* to have no
 * logbooks. [logbooks] null means not loaded yet or the request failed (bad key, offline),
 * where creating one would only fail too. A new WRL account starts with none.
 */
internal fun wrlShouldOfferCreateLogbook(
    apiKey: String,
    logbooks: List<ThirdPartyService.StationProfile>?,
): Boolean = apiKey.isNotBlank() && logbooks != null && logbooks.isEmpty()

/**
 * The failure line under Test Connection. For an account known to have no logbooks, WRL's
 * own detail ("choose a logbook") points at a picker with nothing in it, so say what is
 * actually missing; any other failure keeps WRL's reason.
 */
internal fun wrlTestFailureDetail(
    detail: String?,
    logbooks: List<ThirdPartyService.StationProfile>?,
    noLogbooksMessage: String,
): String? = if (logbooks != null && logbooks.isEmpty()) noLogbooksMessage else detail

/**
 * Dialog for the World Radio League Developer API key and destination logbook (issue #800).
 * WRL is a fixed cloud service, so unlike Cloudlog there is no server address. Test
 * Connection calls [WrlApi.checkConnection] with the typed values — nothing global changes
 * until Save — and then loads the account's logbooks for the picker.
 */
@Composable
private fun WrlSettingsDialog(
    initialApiKey: String,
    initialLogbookId: String,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, logbookId: String) -> Unit,
) {
    var apiKeyInput by remember { mutableStateOf(TextFieldValue(initialApiKey)) }
    var logbookId by remember { mutableStateOf(initialLogbookId) }
    // null = not loaded yet or the request failed; empty = the account really has none.
    var logbooks by remember { mutableStateOf<List<ThirdPartyService.StationProfile>?>(null) }
    var isFetchingLogbooks by remember { mutableStateOf(false) }
    var isCreatingLogbook by remember { mutableStateOf(false) }
    var createError by remember { mutableStateOf<String?>(null) }
    var showLogbookPicker by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Boolean?>(null) }
    var testDetail by remember { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val defaultLabel = stringResource(R.string.settings_wrl_logbook_default)
    val noLogbooksMessage = stringResource(R.string.settings_wrl_no_logbooks)

    LaunchedEffect(Unit) {
        val key = initialApiKey.trim()
        if (key.isNotBlank()) {
            isFetchingLogbooks = true
            logbooks = withContext(Dispatchers.IO) { WrlApi.fetchLogbooksOrNull(key) }
            logbookId = wrlAutoSelectLogbook(logbooks.orEmpty(), logbookId)
            isFetchingLogbooks = false
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        cursorColor = Accent,
        focusedBorderColor = Accent,
        unfocusedBorderColor = BorderStrong,
        focusedLabelColor = Accent,
        unfocusedLabelColor = TextMuted,
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BgSurface2)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_wrl),
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            Text(
                text = stringResource(R.string.settings_wrl_dialog_desc),
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )

            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = {
                    apiKeyInput = it
                    testResult = null
                    testDetail = null
                    logbooks = null
                    createError = null
                },
                label = { Text(stringResource(R.string.settings_api_key)) },
                placeholder = { Text(stringResource(R.string.settings_wrl_api_key_hint), color = TextFaint) },
                singleLine = true,
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                modifier = Modifier.fillMaxWidth(),
            )

            if (isFetchingLogbooks) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(16.dp).height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                    Text(
                        text = stringResource(R.string.settings_wrl_loading_logbooks),
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                Column {
                    Text(
                        text = stringResource(R.string.settings_wrl_logbook),
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = wrlLogbookSelectionLabel(logbooks.orEmpty(), logbookId, defaultLabel),
                        color = TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .background(BgSurface3)
                            .clickable(enabled = !logbooks.isNullOrEmpty()) { showLogbookPicker = true }
                            .padding(12.dp),
                    )
                }

                // A new WRL account has no logbook, and WRL will not accept a contact until
                // it has one — so offer to create it here rather than send the user off to
                // the website and back.
                if (wrlShouldOfferCreateLogbook(apiKeyInput.text, logbooks)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = noLogbooksMessage,
                            color = TextMuted,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    val key = apiKeyInput.text.trim()
                                    isCreatingLogbook = true
                                    createError = null
                                    scope.launch {
                                        val why = StringBuilder()
                                        val created = withContext(Dispatchers.IO) {
                                            WrlApi.createLogbook(
                                                key,
                                                WrlApi.DEFAULT_LOGBOOK_NAME,
                                                GeneralVariables.myCallsign,
                                                why,
                                            )
                                        }
                                        isCreatingLogbook = false
                                        if (created != null) {
                                            logbooks = listOf(created)
                                            logbookId = created.stationId
                                            val check = withContext(Dispatchers.IO) {
                                                WrlApi.checkConnection(key, created.stationId)
                                            }
                                            testResult = check.ok
                                            testDetail = check.detail
                                        } else {
                                            createError = why.toString().ifBlank { null }
                                        }
                                    }
                                },
                                enabled = !isCreatingLogbook && !isTesting,
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.settings_wrl_create_logbook,
                                        WrlApi.DEFAULT_LOGBOOK_NAME,
                                    ),
                                    color = if (isCreatingLogbook) TextFaint else Accent,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (isCreatingLogbook) {
                                CircularProgressIndicator(
                                    modifier = Modifier.width(16.dp).height(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Accent,
                                )
                                Text(
                                    text = stringResource(R.string.settings_wrl_creating_logbook),
                                    color = TextMuted,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                        createError?.let {
                            Text(text = it, color = StatusBad, fontSize = 12.sp)
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    onClick = {
                        val key = apiKeyInput.text.trim()
                        isTesting = true
                        testResult = null
                        testDetail = null
                        scope.launch {
                            // Logbooks first: a lone logbook is chosen automatically (WRL
                            // won't route to it on its own), so the check below tests the
                            // destination uploads will really use. They load even when the
                            // check then fails with "choose a logbook" — the picker is how
                            // the user fixes exactly that.
                            if (key.isNotBlank()) {
                                isFetchingLogbooks = true
                                logbooks = withContext(Dispatchers.IO) { WrlApi.fetchLogbooksOrNull(key) }
                                logbookId = wrlAutoSelectLogbook(logbooks.orEmpty(), logbookId)
                                isFetchingLogbooks = false
                            }
                            val selected = logbookId
                            val check = withContext(Dispatchers.IO) {
                                WrlApi.checkConnection(key, selected)
                            }
                            testResult = check.ok
                            testDetail = check.detail
                            isTesting = false
                        }
                    },
                    enabled = !isTesting,
                ) {
                    Text(
                        text = stringResource(R.string.common_test_connection),
                        color = if (isTesting) TextFaint else Accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .width(16.dp)
                            .height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                }
                if (testResult != null) {
                    Text(
                        text = if (testResult == true) stringResource(R.string.common_pass)
                        else stringResource(R.string.common_fail),
                        color = if (testResult == true) StatusConfirmed else StatusBad,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
            }
            val detail = wrlTestFailureDetail(testDetail, logbooks, noLogbooksMessage)
            if (testResult == false && !detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = StatusBad,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel), color = TextMuted)
                }
                TextButton(
                    onClick = { onSave(apiKeyInput.text.trim(), logbookId) },
                ) {
                    Text(stringResource(R.string.action_save), color = Accent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    val pickable = logbooks.orEmpty()
    if (showLogbookPicker && pickable.isNotEmpty()) {
        ListPickerDialog(
            title = stringResource(R.string.settings_wrl_logbook),
            items = wrlLogbookPickerItems(pickable, defaultLabel),
            selectedIndex = wrlLogbookPickerIndex(pickable, logbookId),
            onDismiss = { showLogbookPicker = false },
            onSelect = { index ->
                logbookId = wrlLogbookIdAt(pickable, index)
                testResult = null
                testDetail = null
                showLogbookPicker = false
            },
        )
    }
}

/**
 * Dialog for configuring the QRZ Logbook API key — the credential QRZ QSO uploads
 * require (distinct from the XML username/password used for avatar lookups). Includes
 * a Test Connection button that calls [ThirdPartyService.CheckQRZConnection].
 */
@Composable
private fun QrzLogbookDialog(
    initialApiKey: String,
    onDismiss: () -> Unit,
    onSave: (apiKey: String) -> Unit,
) {
    var apiKeyInput by remember { mutableStateOf(TextFieldValue(initialApiKey)) }
    var testResult by remember { mutableStateOf<Boolean?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Test Connection writes the typed key into GeneralVariables.qrzApiKey so the
    // STATUS call uses it. If the user dismisses without saving, that in-memory key
    // would otherwise persist and could drive real uploads even though it was never
    // committed. Restore the persisted value on every dismiss path (back/outside/Cancel).
    val handleDismiss = {
        GeneralVariables.qrzApiKey = initialApiKey
        onDismiss()
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        cursorColor = Accent,
        focusedBorderColor = Accent,
        unfocusedBorderColor = BorderStrong,
        focusedLabelColor = Accent,
        unfocusedLabelColor = TextMuted,
    )

    Dialog(onDismissRequest = handleDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BgSurface2)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_qrz_logbook),
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            Text(
                text = stringResource(R.string.settings_qrz_logbook_desc),
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )

            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = { apiKeyInput = it; testResult = null },
                label = { Text(stringResource(R.string.settings_api_key)) },
                placeholder = { Text(stringResource(R.string.settings_qrz_api_key_hint), color = TextFaint) },
                singleLine = true,
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                modifier = Modifier.fillMaxWidth(),
            )

            // Test Connection
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    onClick = {
                        // Write the typed key so the STATUS test uses the current input.
                        GeneralVariables.qrzApiKey = apiKeyInput.text.trim()
                        isTesting = true
                        testResult = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                ThirdPartyService.CheckQRZConnection()
                            }
                            testResult = result
                            isTesting = false
                        }
                    },
                    enabled = !isTesting,
                ) {
                    Text(
                        text = stringResource(R.string.common_test_connection),
                        color = if (isTesting) TextFaint else Accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .width(16.dp)
                            .height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                }
                if (testResult != null) {
                    Text(
                        text = if (testResult == true) stringResource(R.string.common_pass)
                        else stringResource(R.string.common_fail),
                        color = if (testResult == true) StatusConfirmed else StatusBad,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = handleDismiss) {
                    Text(stringResource(R.string.action_cancel), color = TextMuted)
                }
                TextButton(
                    onClick = { onSave(apiKeyInput.text.trim()) },
                ) {
                    Text(stringResource(R.string.action_save), color = Accent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun QrzCredsDialog(
    initialUsername: String,
    initialPassword: String,
    onDismiss: () -> Unit,
    onSave: (username: String, password: String) -> Unit,
) {
    var userInput by remember { mutableStateOf(TextFieldValue(initialUsername)) }
    var passInput by remember { mutableStateOf(TextFieldValue(initialPassword)) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        cursorColor = Accent,
        focusedBorderColor = Accent,
        unfocusedBorderColor = BorderStrong,
        focusedLabelColor = Accent,
        unfocusedLabelColor = TextMuted,
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BgSurface2)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_qrz_profile_lookup),
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            Text(
                text = stringResource(R.string.settings_qrz_creds_desc),
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
            // Only once QRZ has actually turned the app away in this run: it
            // is the one place that says why callsigns lost their photos.
            if (radio.ks3ckc.ft8af.qrz.QrzWebClient.isBlocked()) {
                Text(
                    text = stringResource(R.string.settings_qrz_page_blocked),
                    color = TextPrimary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }

            OutlinedTextField(
                value = userInput,
                onValueChange = { userInput = it; testResult = null },
                label = { Text(stringResource(R.string.settings_username)) },
                placeholder = { Text(stringResource(R.string.settings_username_hint), color = TextFaint) },
                singleLine = true,
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                // QRZ usernames are callsigns, so advertise Username (not EmailAddress).
                modifier = Modifier
                    .fillMaxWidth()
                    .autofill(CredentialFieldRole.USERNAME) {
                        userInput = TextFieldValue(it, selection = TextRange(it.length)); testResult = null
                    },
            )

            OutlinedTextField(
                value = passInput,
                onValueChange = { passInput = it; testResult = null },
                label = { Text(stringResource(R.string.settings_password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                colors = fieldColors,
                textStyle = TextStyle(fontSize = 14.sp),
                modifier = Modifier
                    .fillMaxWidth()
                    .autofill(CredentialFieldRole.PASSWORD) {
                        passInput = TextFieldValue(it, selection = TextRange(it.length)); testResult = null
                    },
            )

            // Test Connection
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    onClick = {
                        GeneralVariables.qrzXmlUsername = userInput.text.trim()
                        GeneralVariables.qrzXmlPassword = passInput.text
                        isTesting = true
                        testResult = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                radio.ks3ckc.ft8af.qrz.QrzXmlClient.testConnection()
                            }
                            testResult = result
                            isTesting = false
                        }
                    },
                    enabled = !isTesting,
                ) {
                    Text(
                        text = stringResource(R.string.common_test_connection),
                        color = if (isTesting) TextFaint else Accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .width(16.dp)
                            .height(16.dp),
                        strokeWidth = 2.dp,
                        color = Accent,
                    )
                }
                if (testResult != null) {
                    val ok = testResult == "OK"
                    Text(
                        text = if (ok) stringResource(R.string.common_pass) else testResult!!,
                        color = if (ok) StatusConfirmed else StatusBad,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel), color = TextMuted)
                }
                TextButton(
                    onClick = {
                        onSave(userInput.text.trim(), passInput.text)
                    },
                ) {
                    Text(stringResource(R.string.action_save), color = Accent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
