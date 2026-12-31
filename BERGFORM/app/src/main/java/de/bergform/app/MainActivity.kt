package de.bergform.app

import android.app.Activity
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.contracts.ExerciseRouteRequestContract
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.bergform.app.data.*
import de.bergform.app.health.HealthConnectGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { BergformApp() }
    }
}

private val Pine = Color(0xFF163B35)
private val Lime = Color(0xFFD4F27A)
private val Paper = Color(0xFFF4F5EF)
private val Ink = Color(0xFF17231F)

private val healthRideCandidateSaver = listSaver<HealthRideCandidate?, Any>(
    save = { candidate ->
        if (candidate == null) emptyList() else listOf(
            candidate.recordId, candidate.name, candidate.startEpochMs,
            candidate.endEpochMs, candidate.durationSeconds
        )
    },
    restore = { saved ->
        if (saved.size != 5) null else HealthRideCandidate(
            recordId = saved[0] as String,
            name = saved[1] as String,
            startEpochMs = saved[2] as Long,
            endEpochMs = saved[3] as Long,
            durationSeconds = saved[4] as Double
        )
    }
)

@Composable
private fun BergformApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { RideStore(context) }
    val rides by store.rides.collectAsStateWithLifecycle(initialValue = emptyList())
    val themeMode by store.themeMode.collectAsStateWithLifecycle(initialValue = "system")
    val dark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    val colors = if (dark) darkColorScheme(
        primary = Lime, onPrimary = Color(0xFF18251A), secondary = Color(0xFFA8C9B5),
        background = Color(0xFF0D1714), surface = Color(0xFF17231F), onSurface = Color(0xFFE9F0E9),
        onBackground = Color(0xFFE9F0E9), surfaceVariant = Color(0xFF26362F)
    ) else lightColorScheme(
        primary = Pine, onPrimary = Color.White, secondary = Color(0xFF567C63),
        background = Paper, surface = Color.White, onSurface = Ink, onBackground = Ink,
        surfaceVariant = Color(0xFFE8ECE3)
    )

    MaterialTheme(colorScheme = colors, typography = Typography()) {
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        val gateway = remember { HealthConnectGateway(context) }
        var page by rememberSaveable { mutableIntStateOf(0) }
        var pendingFit by remember { mutableStateOf<Ride?>(null) }
        var fitWithoutMotor by remember { mutableStateOf(true) }
        var pendingHealth by rememberSaveable(stateSaver = healthRideCandidateSaver) {
            mutableStateOf<HealthRideCandidate?>(null)
        }
        var healthWithoutMotor by rememberSaveable { mutableStateOf(true) }
        var healthCandidates by remember { mutableStateOf<List<HealthRideCandidate>?>(null) }
        var healthBusy by remember { mutableStateOf(false) }
        var importingHealthId by remember { mutableStateOf<String?>(null) }
        var selectedRide by remember { mutableStateOf<Ride?>(null) }
        var healthInfo by remember { mutableStateOf<String?>(null) }

        fun notify(message: String) { scope.launch { snackbar.showSnackbar(message) } }
        suspend fun loadHealthRides() {
            healthBusy = true
            try {
                val granted = gateway.grantedPermissions()
                if (HealthConnectGateway.sessionPermission !in granted) {
                    healthInfo = "Zum Anzeigen deiner Samsung-Health-Radtouren benötigt BERGFORM die Freigabe für Trainingseinheiten. Weitere Messwerte werden erst nach deiner Auswahl einer Tour angefragt."
                    healthCandidates = null
                } else {
                    healthCandidates = withContext(Dispatchers.IO) { gateway.listBikeSessions() }
                    healthInfo = null
                }
            } catch (e: Exception) {
                healthInfo = e.message ?: "Health Connect konnte nicht gelesen werden."
            } finally { healthBusy = false }
        }

        suspend fun finishHealthImport(candidate: HealthRideCandidate, route: ExerciseRoute?) {
            try {
                val ride = withContext(Dispatchers.IO) {
                    gateway.importSelected(candidate, route, healthWithoutMotor)
                }
                when (store.addOrMerge(ride)) {
                    RideSaveResult.ADDED -> notify(if (ride.route.isNotEmpty()) "Ausgewählte Tour mit GPS-Route importiert." else "Ausgewählte Tour ohne GPS-Route importiert.")
                    RideSaveResult.MERGED -> notify("Die ausgewählte Tour wurde mit dem vorhandenen Fahrteintrag zusammengeführt.")
                    RideSaveResult.ALREADY_IMPORTED -> notify("Diese Samsung-Health-Tour wurde bereits importiert.")
                }
            } catch (e: Exception) {
                notify(e.message ?: "Die ausgewählte Tour konnte nicht importiert werden.")
            } finally {
                pendingHealth = null
                importingHealthId = null
                healthCandidates = null
            }
        }

        val routeLauncher = rememberLauncherForActivityResult(ExerciseRouteRequestContract()) { route: ExerciseRoute? ->
            val candidate = pendingHealth
            if (candidate != null) scope.launch { finishHealthImport(candidate, route) }
        }

        suspend fun requestRouteOrImport(candidate: HealthRideCandidate) {
            val result = try {
                withContext(Dispatchers.IO) { gateway.getRouteResult(candidate) }
            } catch (_: Exception) {
                // A route permission/provider problem must not discard the selected
                // activity's other metrics. Import the ride without its GPS track.
                notify("Die GPS-Route war nicht verfügbar. Die übrigen freigegebenen Messwerte werden trotzdem übernommen.")
                finishHealthImport(candidate, null)
                return
            }
            when (result) {
                is ExerciseRouteResult.Data -> finishHealthImport(candidate, result.exerciseRoute)
                is ExerciseRouteResult.ConsentRequired -> routeLauncher.launch(candidate.recordId)
                is ExerciseRouteResult.NoData -> finishHealthImport(candidate, null)
                else -> finishHealthImport(candidate, null)
            }
        }

        val healthSessionPermissionLauncher = rememberLauncherForActivityResult(
            PermissionController.createRequestPermissionResultContract()
        ) { granted ->
            if (HealthConnectGateway.sessionPermission in granted) {
                scope.launch { loadHealthRides() }
            } else {
                healthBusy = false
                notify("Ohne die Freigabe für Trainingseinheiten kann BERGFORM keine Radtouren anzeigen.")
            }
        }

        fun openHealthImport() {
            healthInfo = null
            if (!HealthConnectGateway.isAvailable(context)) {
                healthInfo = "Health Connect ist nicht verfügbar. Installiere bzw. aktualisiere Health Connect und aktiviere die Verbindung mit Samsung Health."
                return
            }
            healthWithoutMotor = true
            scope.launch {
                try {
                    val granted = gateway.grantedPermissions()
                    if (HealthConnectGateway.sessionPermission !in granted) {
                        healthBusy = true
                        healthSessionPermissionLauncher.launch(setOf(HealthConnectGateway.sessionPermission))
                    } else {
                        loadHealthRides()
                    }
                } catch (e: Exception) {
                    healthBusy = false
                    healthInfo = e.message ?: "Health Connect konnte nicht geöffnet werden."
                }
            }
        }

        val healthMetricPermissionLauncher = rememberLauncherForActivityResult(
            PermissionController.createRequestPermissionResultContract()
        ) { _ ->
            // The result may contain only permissions involved in this request.
            // Read the full current grant set to avoid warning about permissions
            // that had already been granted before this activity was selected.
            scope.launch {
                val grantedNow = runCatching { gateway.grantedPermissions() }.getOrDefault(emptySet())
                val missing = HealthConnectGateway.metricPermissions - grantedNow
                if (missing.isNotEmpty()) {
                    notify("Einige Messwerte wurden nicht freigegeben; diese Werte bleiben im Import leer.")
                }
                pendingHealth?.let { requestRouteOrImport(it) }
            }
        }

        val fitPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    try {
                        val ride = withContext(Dispatchers.IO) {
                            val name = queryDisplayName(context, uri)
                            val mimeType = context.contentResolver.getType(uri).orEmpty()
                            if (name.endsWith(".gpx", ignoreCase = true) || mimeType.contains("gpx", ignoreCase = true)) {
                                GpxImporter.parse(context.contentResolver, uri, name)
                            } else {
                                FitImporter.parse(context.contentResolver, uri, name)
                            }
                        }
                        fitWithoutMotor = true
                        pendingFit = ride
                    } catch (e: Exception) {
                        notify(e.message ?: "Fahrtdatei konnte nicht gelesen werden.")
                    }
                }
            }
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    val labels = listOf("Start", "Trainieren", "Fahrten", "Mehr")
                    val icons = listOf(Icons.Default.Home, Icons.Default.FitnessCenter, Icons.Default.DirectionsBike, Icons.Default.Tune)
                    labels.forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = page == index,
                            onClick = { page = index },
                            icon = { Icon(icons[index], contentDescription = label) },
                            label = { Text(label, fontSize = 11.sp) },
                            alwaysShowLabel = true
                        )
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (page) {
                    0 -> HomeScreen(
                        rides = rides,
                        onGoPlan = { page = 1 },
                        onGoRides = { page = 2 },
                        onSaveClimb = { attempt ->
                            scope.launch {
                                store.addOrMerge(attempt)
                                notify("Bergtest gespeichert.")
                            }
                        }
                    )
                    1 -> PlanScreen(onSaveClimb = { attempt ->
                        scope.launch {
                            store.addOrMerge(attempt)
                            notify("Bergtest gespeichert.")
                        }
                    })
                    2 -> RidesScreen(
                        rides = rides,
                        onFitImport = { fitPicker.launch(arrayOf("application/octet-stream", "application/vnd.ant.fit", "application/gpx+xml", "application/xml", "text/xml", "*/*")) },
                        onHealthImport = { openHealthImport() },
                        onRideClick = { selectedRide = it },
                        busy = healthBusy
                    )
                    else -> SettingsScreen(
                        themeMode = themeMode,
                        onThemeChange = { mode -> scope.launch { store.setThemeMode(mode) } },
                        onHealthConnect = { openHealthImport() }
                    )
                }
            }
        }

        pendingFit?.let { ride ->
            AlertDialog(
                onDismissRequest = { pendingFit = null },
                title = { Text(if (ride.source.startsWith("GPX")) "GPX-Datei erkannt" else "FIT-Datei erkannt") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${formatDistance(ride.distanceMeters)} · ${formatDuration(ride.durationSeconds)}")
                        Text("${ride.route.size} GPS-Punkte · ${ride.samples.size} Messpunkte")
                        if (ride.source.startsWith("GPX")) {
                            Text("GPX enthält normalerweise keine Watt-, Puls- oder Trittfrequenzdaten.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = fitWithoutMotor, onCheckedChange = { fitWithoutMotor = it })
                            Text("Ohne Motorunterstützung")
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            when (store.addOrMerge(ride.copy(withoutMotor = fitWithoutMotor))) {
                                RideSaveResult.ADDED -> notify("Fahrt lokal gespeichert.")
                                RideSaveResult.MERGED -> notify("Die Fahrt wurde mit einem vorhandenen Eintrag zusammengeführt.")
                                RideSaveResult.ALREADY_IMPORTED -> notify("Diese Datei wurde bereits importiert.")
                            }
                            pendingFit = null
                            page = 2
                        }
                    }) { Text("Übernehmen") }
                },
                dismissButton = { TextButton(onClick = { pendingFit = null }) { Text("Abbrechen") } }
            )
        }

        healthCandidates?.let { candidates ->
            AlertDialog(
                onDismissRequest = { if (importingHealthId == null) healthCandidates = null },
                title = { Text("Samsung-Health-Touren") },
                text = {
                    Column(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                        Text("Nur die Tour, die du antippst, wird importiert.", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = healthWithoutMotor, onCheckedChange = { healthWithoutMotor = it }, enabled = importingHealthId == null)
                            Text("Ohne Motorunterstützung", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (candidates.isEmpty()) Text("Keine Samsung-Health-Radtouren der letzten 30 Tage gefunden. Prüfe, ob Samsung Health die Aktivität bereits mit Health Connect synchronisiert hat.")
                        LazyColumn {
                            items(candidates, key = { it.recordId }) { candidate ->
                                val alreadyImported = rides.any { saved ->
                                    "health-connect:${candidate.recordId}" in saved.sourceId.split('|')
                                }
                                Row(
                                    Modifier.fillMaxWidth().clickable(enabled = importingHealthId == null) {
                                        pendingHealth = candidate
                                        importingHealthId = candidate.recordId
                                        scope.launch {
                                            try {
                                                // Ask for optional metrics only after one concrete activity was selected.
                                                val missing = HealthConnectGateway.metricPermissions - gateway.grantedPermissions()
                                                if (missing.isNotEmpty()) healthMetricPermissionLauncher.launch(missing)
                                                else requestRouteOrImport(candidate)
                                            } catch (e: Exception) {
                                                notify(e.message ?: "Die ausgewählte Tour konnte nicht vorbereitet werden.")
                                                pendingHealth = null
                                                importingHealthId = null
                                            }
                                        }
                                    }.padding(vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(candidate.name, fontWeight = FontWeight.SemiBold)
                                        val activityInfo = "${formatDate(candidate.startEpochMs)} · ${formatDuration(candidate.durationSeconds)}"
                                        Text(
                                            if (alreadyImported) "$activityInfo · bereits importiert – antippen, um fehlende Daten nachzuladen"
                                            else activityInfo,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (importingHealthId == candidate.recordId) {
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            if (alreadyImported) Icons.Default.Refresh else Icons.Default.Add,
                                            contentDescription = if (alreadyImported) "Fehlende Daten erneut laden" else "Diese Tour importieren",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { if (importingHealthId == null) healthCandidates = null }, enabled = importingHealthId == null) { Text("Schließen") } }
            )
        }

        healthInfo?.let { message ->
            AlertDialog(onDismissRequest = { healthInfo = null }, title = { Text("Samsung Health") },
                text = { Text(message) }, confirmButton = { TextButton(onClick = { healthInfo = null }) { Text("OK") } })
        }

        selectedRide?.let { ride ->
            RideDetailDialog(
                ride = ride,
                onDismiss = { selectedRide = null },
                onMotorAssistanceChange = { withoutMotor ->
                    val updated = ride.copy(withoutMotor = withoutMotor)
                    scope.launch {
                        try {
                            store.updateRide(updated)
                            selectedRide = updated
                            notify(if (withoutMotor) "Fahrt als Training ohne Motor markiert." else "Fahrt als motorunterstützt markiert.")
                        } catch (e: Exception) {
                            notify(e.message ?: "Die Fahrt konnte nicht aktualisiert werden.")
                        }
                    }
                },
                onDelete = {
                    scope.launch {
                        store.deleteRide(ride.id)
                        selectedRide = null
                        notify("Fahrt gelöscht.")
                    }
                }
            )
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String {
    val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    return cursor?.use { if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) ?: "Fahrt.fit" else "Fahrt.fit" } ?: "Fahrt.fit"
}

@Composable
private fun Header(title: String, subtitle: String? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.7).sp)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeScreen(
    rides: List<Ride>,
    onGoPlan: () -> Unit,
    onGoRides: () -> Unit,
    onSaveClimb: (Ride) -> Unit
) {
    var showClimbDialog by rememberSaveable { mutableStateOf(false) }
    val recordedRides = rides.filterNot { it.isTargetClimbTest }
    val trainingRides = recordedRides.filter { it.withoutMotor }
    val totalKm = trainingRides.sumOf { it.distanceMeters ?: 0.0 } / 1000.0
    val totalAscent = trainingRides.sumOf { it.ascentMeters ?: 0.0 }
    val includesEstimatedValues = trainingRides.any { it.distanceEstimated || it.ascentEstimated }
    val latest = trainingRides.firstOrNull()
    val climbAttempts = rides.filter { it.isTargetClimbTest && it.withoutMotor && it.durationSeconds != null }
        .sortedByDescending { it.startEpochMs }
    val fastestClimb = climbAttempts.minByOrNull { it.durationSeconds ?: Double.MAX_VALUE }
    val bestContinuousClimb = climbAttempts.filter { it.climbStops == 0 }
        .minByOrNull { it.durationSeconds ?: Double.MAX_VALUE }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("BERGFORM", "Dein Weg zum starken Anstieg") }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp), colors = CardDefaults.cardColors(containerColor = Pine), shape = RoundedCornerShape(28.dp)) {
                Column(Modifier.padding(22.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(color = Lime.copy(alpha = 0.18f), shape = CircleShape) { Icon(Icons.Default.Terrain, null, Modifier.padding(10.dp), tint = Lime) }
                        Spacer(Modifier.width(10.dp))
                        Text("DEIN ZIEL", color = Lime, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("1,9 km", color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.ExtraBold)
                    Text("168 Höhenmeter · Ø 8,8 %", color = Color(0xFFD7E1D8))
                    Spacer(Modifier.height(18.dp))
                    Text("Kontrolliert hochfahren. Ohne Zwischenstopp.", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (bestContinuousClimb != null || fastestClimb != null) {
                        Spacer(Modifier.height(10.dp))
                        if (bestContinuousClimb != null) {
                            Text("Bester durchgehender Versuch: ${formatDuration(bestContinuousClimb.durationSeconds)}", color = Lime, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        } else if (fastestClimb != null) {
                            Text("Schnellster Versuch: ${formatDuration(fastestClimb.durationSeconds)} · ${fastestClimb.climbStops ?: 0} Stopps", color = Color(0xFFD7E1D8), style = MaterialTheme.typography.bodyMedium)
                        }
                        val latestAttempt = climbAttempts.first()
                        val bestId = bestContinuousClimb?.id ?: fastestClimb?.id
                        if (latestAttempt.id != bestId) {
                            Text("Letzter Versuch: ${formatDuration(latestAttempt.durationSeconds)} · ${latestAttempt.climbStops ?: 0} Stopps", color = Color(0xFFD7E1D8), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Button(onClick = onGoPlan, colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink), shape = RoundedCornerShape(14.dp)) {
                        Text("Trainingsplan öffnen", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(8.dp)); Icon(Icons.Default.ArrowForward, null)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
        item {
            OutlinedButton(
                onClick = { showClimbDialog = true },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Flag, null); Spacer(Modifier.width(8.dp)); Text("Zielanstieg dokumentieren")
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
        item {
            Column(Modifier.padding(horizontal = 18.dp)) {
                Text("Trainingswerte ohne Motorunterstützung", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(7.dp))
            }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatCard("Fahrten", trainingRides.size.toString(), Icons.Default.DirectionsBike, Modifier.weight(1f))
                StatCard("Kilometer", String.format(Locale.GERMANY, "%.1f", totalKm), Icons.Default.Route, Modifier.weight(1f))
                StatCard("Höhenmeter", "${totalAscent.toInt()} m", Icons.Default.Terrain, Modifier.weight(1f))
            }
            if (includesEstimatedValues) {
                Text(
                    "Gesamtwerte enthalten auch GPS-Schätzungen; einzelne geschätzte Werte sind in den Fahrtdetails markiert.",
                    Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Letzte Fahrt ohne Motor", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onGoRides) { Text("Alle anzeigen") }
            }
        }
        if (latest != null) item { RideRow(latest, Modifier.padding(horizontal = 16.dp)) }
        else item {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(20.dp)) {
                    Icon(Icons.Default.AddRoad, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp))
                    Text("Noch keine Trainingsfahrt ohne Motor", fontWeight = FontWeight.SemiBold)
                    Text("Importiere eine FIT- oder GPX-Datei oder wähle gezielt eine Tour aus Samsung Health. Fahrten mit Motor erscheinen in der vollständigen Fahrtenliste.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (showClimbDialog) {
        ClimbAttemptDialog(
            onDismiss = { showClimbDialog = false },
            onSave = { attempt -> onSaveClimb(attempt); showClimbDialog = false }
        )
    }
}

@Composable
private fun ClimbAttemptDialog(onDismiss: () -> Unit, onSave: (Ride) -> Unit) {
    var minutes by rememberSaveable { mutableStateOf("") }
    var seconds by rememberSaveable { mutableStateOf("00") }
    var stops by rememberSaveable { mutableStateOf("0") }
    var withoutMotor by rememberSaveable { mutableStateOf(true) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Zielanstieg dokumentieren") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1,9 km · 168 Höhenmeter · durchschnittlich 8,8 %", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Nur einen vollständig gefahrenen Versuch eintragen.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(3); error = null }, label = { Text("Minuten") }, modifier = Modifier.weight(1f), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(seconds, { seconds = it.filter(Char::isDigit).take(2); error = null }, label = { Text("Sekunden") }, modifier = Modifier.weight(1f), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                OutlinedTextField(stops, { stops = it.filter(Char::isDigit).take(2); error = null }, label = { Text("Anzahl Stopps") }, modifier = Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = withoutMotor, onCheckedChange = { withoutMotor = it })
                    Text("Ohne Motorunterstützung")
                }
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val minValue = minutes.toIntOrNull()
                val secValue = seconds.toIntOrNull()
                val stopValue = stops.toIntOrNull()
                if (minValue == null || secValue == null || secValue !in 0..59 || stopValue == null || minValue < 0 || stopValue < 0 || minValue * 60 + secValue <= 0) {
                    error = "Bitte gib eine gültige Zeit und eine Stopps-Anzahl ein."
                } else {
                    val totalSeconds = (minValue * 60 + secValue).toDouble()
                    val now = System.currentTimeMillis()
                    onSave(Ride(
                        source = "Zielanstieg (manuell)",
                        sourceId = "target-climb:$now",
                        startEpochMs = now,
                        durationSeconds = totalSeconds,
                        distanceMeters = 1900.0,
                        ascentMeters = 168.0,
                        avgSpeedMps = 1900.0 / totalSeconds,
                        withoutMotor = withoutMotor,
                        isTargetClimbTest = true,
                        climbStops = stopValue
                    ))
                }
            }) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

@Composable
private fun StatCard(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(12.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(19.dp))
            Spacer(Modifier.height(9.dp))
            Text(value, fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, maxLines = 1)
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

private data class Workout(
    val day: String,
    val title: String,
    val detail: String,
    val warmup: Int,
    val work: Int,
    val rest: Int,
    val rounds: Int,
    val cooldown: Int,
    val isTargetClimb: Boolean = false
) {
    val duration: Int get() = warmup + work * rounds + rest * (rounds - 1).coerceAtLeast(0) + cooldown

    fun phases(): List<TimerPhase> = buildList {
        if (warmup > 0) add(TimerPhase("Aufwärmen", warmup * 60))
        repeat(rounds) { index ->
            add(TimerPhase(if (rounds > 1) "Belastung · ${index + 1}/$rounds" else "Hauptteil", work * 60))
            if (rest > 0 && index < rounds - 1) add(TimerPhase("Erholung", rest * 60))
        }
        if (cooldown > 0) add(TimerPhase("Ausrollen", cooldown * 60))
    }
}

private data class TimerPhase(val label: String, val seconds: Int)

private val plan = listOf(
    listOf(
        Workout("MO", "Kraftintervalle", "4 × 3 min zügig · dazwischen 3 min locker", 7, 3, 3, 4, 7),
        Workout("MI", "Lockere Ausfahrt", "30 min im Gesprächstempo", 5, 30, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "20 min ruhig und gleichmäßig", 5, 20, 0, 1, 5),
        Workout("SO", "Bergintervalle", "4 × 2 min bergauf · locker zurück", 8, 2, 3, 4, 8)
    ),
    listOf(
        Workout("MO", "Kraftintervalle", "4 × 3 min zügig · 3 min locker", 7, 3, 3, 4, 7),
        Workout("MI", "Lockere Ausfahrt", "35 min im Gesprächstempo", 5, 35, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "25 min ruhig und gleichmäßig", 5, 25, 0, 1, 5),
        Workout("SO", "Bergintervalle", "4 × 2 min bergauf · locker zurück", 8, 2, 3, 4, 8)
    ),
    listOf(
        Workout("MO", "Kraftintervalle", "4 × 4 min zügig · 3 min locker", 8, 4, 3, 4, 7),
        Workout("MI", "Lockere Ausfahrt", "40 min im Gesprächstempo", 5, 40, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "30 min ruhig und gleichmäßig", 5, 30, 0, 1, 5),
        Workout("SO", "Bergintervalle", "5 × 2 min bergauf · locker zurück", 8, 2, 3, 5, 8)
    ),
    listOf(
        Workout("MO", "Entlastungsintervalle", "3 × 3 min kontrolliert · nicht ausbelasten", 8, 3, 3, 3, 7),
        Workout("MI", "Lockere Ausfahrt", "30 min sehr entspannt", 5, 30, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "20 min locker", 5, 20, 0, 1, 5),
        Workout("SO", "Kurze Bergintervalle", "3 × 2 min bergauf · locker zurück", 8, 2, 3, 3, 8)
    ),
    listOf(
        Workout("MO", "Kraftintervalle", "4 × 4 min kräftig, aber kontrolliert", 8, 4, 3, 4, 7),
        Workout("MI", "Lockere Ausfahrt", "45 min im Gesprächstempo", 5, 45, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "35 min ruhig und gleichmäßig", 5, 35, 0, 1, 5),
        Workout("SO", "Bergintervalle", "4 × 3 min bergauf · locker zurück", 8, 3, 3, 4, 8)
    ),
    listOf(
        Workout("MO", "Kraftintervalle", "4 × 5 min kräftig, aber kontrolliert", 8, 5, 3, 4, 7),
        Workout("MI", "Lockere Ausfahrt", "50 min im Gesprächstempo", 5, 50, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "40 min ruhig und gleichmäßig", 5, 40, 0, 1, 5),
        Workout("SO", "Bergintervalle", "4 × 3 min bergauf · locker zurück", 8, 3, 3, 4, 8)
    ),
    listOf(
        Workout("MO", "Kürzere Kraftintervalle", "3 × 5 min · nicht bis ans Limit", 8, 5, 3, 3, 7),
        Workout("MI", "Lockere Ausfahrt", "40 min locker", 5, 40, 0, 1, 5),
        Workout("FR", "Grundlagenausdauer", "30 min ruhig", 5, 30, 0, 1, 5),
        Workout("SO", "Bergspezifisch", "2 × 4 min am Anstieg · vollständig erholen", 10, 4, 5, 2, 8)
    ),
    listOf(
        Workout("MO", "Aktivierung", "2 × 3 min locker-zügig", 8, 3, 3, 2, 6),
        Workout("MI", "Sehr lockere Ausfahrt", "25 min entspannt", 5, 25, 0, 1, 5),
        Workout("SO", "Zielanstieg", "Aufwärmen · 1,9 km kontrolliert versuchen · Zeit und Stopps dokumentieren", 10, 15, 0, 1, 5, isTargetClimb = true)
    )
)

@Composable
private fun PlanScreen(onSaveClimb: (Ride) -> Unit) {
    var week by rememberSaveable { mutableIntStateOf(0) }
    var timerWorkout by remember { mutableStateOf<Workout?>(null) }
    var showClimbDialog by rememberSaveable { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("Trainingsplan", "8 Wochen · 3–4 Einheiten pro Woche") }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text("Woche ${week + 1} von 8", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (0..7).forEach { index ->
                        FilterChip(selected = week == index, onClick = { week = index }, label = { Text("${index + 1}") })
                    }
                }
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { (week + 1) / 8f }, modifier = Modifier.fillMaxWidth().height(7.dp), color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Text("MO / FR: Ergometer · MI / SO: draußen · DI / DO / SA: Ruhetage. Zügige Intervalle etwa 6–7 von 10, nicht sprinten. Bei lockeren Fahrten solltest du noch in ganzen Sätzen sprechen können.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        items(plan[week]) { workout ->
            WorkoutCard(workout) {
                if (workout.isTargetClimb) showClimbDialog = true else timerWorkout = workout
            }
        }
        item {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(18.dp)) {
                Text("Jede Einheit enthält Aufwärmen und Ausrollen. Zwischen den Trainingstagen erholen. Überspringe eine Einheit, wenn du noch müde bist; bei Schmerzen oder Krankheit pausieren. Watt-Zielwerte werden bewusst nicht vorgegeben, solange keine belastbare Leistungsdiagnostik vorliegt.", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    timerWorkout?.let { workout -> IntervalTimerDialog(workout) { timerWorkout = null } }
    if (showClimbDialog) {
        ClimbAttemptDialog(
            onDismiss = { showClimbDialog = false },
            onSave = { attempt -> onSaveClimb(attempt); showClimbDialog = false }
        )
    }
}

@Composable
private fun WorkoutCard(workout: Workout, onStart: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) {
                Text(workout.day, Modifier.padding(horizontal = 10.dp, vertical = 12.dp), color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text(workout.title, fontWeight = FontWeight.Bold)
                Text(workout.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (workout.isTargetClimb) "Nach dem Aufwärmen: 1,9 km · draußen"
                    else "ca. ${workout.duration} min · ${if (workout.day == "MO" || workout.day == "FR") "Ergometer" else "draußen"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(onClick = onStart) {
                Icon(if (workout.isTargetClimb) Icons.Default.Flag else Icons.Default.PlayCircle,
                    if (workout.isTargetClimb) "Bergtest dokumentieren" else "Timer starten",
                    tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun IntervalTimerDialog(workout: Workout, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val phases = remember(workout) { workout.phases() }
    var phaseIndex by rememberSaveable(workout.title, workout.day) { mutableIntStateOf(0) }
    var remaining by rememberSaveable(workout.title, workout.day) { mutableIntStateOf(phases.firstOrNull()?.seconds ?: 0) }
    var running by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }

    DisposableEffect(running) {
        val window = (context as? Activity)?.window
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    LaunchedEffect(running, phaseIndex, remaining, finished) {
        if (running && !finished) {
            kotlinx.coroutines.delay(1000)
            if (remaining > 1) {
                remaining--
            } else if (phaseIndex < phases.lastIndex) {
                phaseIndex++
                remaining = phases[phaseIndex].seconds
            } else {
                remaining = 0
                finished = true
                running = false
            }
        }
    }

    val currentPhase = phases.getOrNull(phaseIndex)
    val totalPhaseSeconds = phases.sumOf { it.seconds }.coerceAtLeast(1)
    val completedPhaseSeconds = phases.take(phaseIndex).sumOf { it.seconds }
    val currentPhaseElapsed = (currentPhase?.seconds ?: 0) - remaining
    val overallProgress = if (finished) 1f else ((completedPhaseSeconds + currentPhaseElapsed).toFloat() / totalPhaseSeconds).coerceIn(0f, 1f)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(workout.title) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (finished) "Einheit beendet" else currentPhase?.label ?: "Bereit",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                Text(String.format(Locale.GERMANY, "%02d:%02d", remaining / 60, remaining % 60), fontSize = 48.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    if (phases.isNotEmpty()) "Abschnitt ${phaseIndex + 1} von ${phases.size}" else "Keine Zeitabschnitte",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { overallProgress },
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Gesamtdauer ca. ${workout.duration} min · Bildschirm bleibt während des Timers an", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (finished) onDismiss() else running = !running
            }) { Text(if (running) "Pause" else if (finished) "Fertig" else "Start") }
        },
        dismissButton = {
            TextButton(onClick = {
                running = false
                phaseIndex = 0
                remaining = phases.firstOrNull()?.seconds ?: 0
                finished = false
            }) { Text("Zurücksetzen") }
        }
    )
}

@Composable
private fun RidesScreen(
    rides: List<Ride>, onFitImport: () -> Unit, onHealthImport: () -> Unit,
    onRideClick: (Ride) -> Unit, busy: Boolean
) {
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("Fahrten", "Deine Daten bleiben auf diesem Handy") }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onFitImport, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.FileUpload, null); Spacer(Modifier.width(6.dp)); Text("FIT / GPX")
                }
                OutlinedButton(onClick = onHealthImport, modifier = Modifier.weight(1f), enabled = !busy, shape = RoundedCornerShape(14.dp)) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Favorite, null)
                    Spacer(Modifier.width(6.dp)); Text("Samsung Health", maxLines = 1)
                }
            }
        }
        item {
            Text("Samsung Health zeigt nur Radtouren. Du entscheidest bei jeder Fahrt einzeln, ob sie importiert wird.", Modifier.padding(horizontal = 18.dp, vertical = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rides.isEmpty()) item {
            Surface(Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.DirectionsBike, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp)); Text("Noch keine importierten Fahrten", fontWeight = FontWeight.Bold)
                    Text("Wähle eine FIT-/GPX-Datei oder eine einzelne Health-Connect-Tour aus.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        items(rides, key = { it.id }) { ride -> RideRow(ride, Modifier.padding(horizontal = 16.dp, vertical = 5.dp).clickable { onRideClick(ride) }) }
    }
}

@Composable
private fun RideRow(ride: Ride, modifier: Modifier = Modifier) {
    Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Default.DirectionsBike, null, Modifier.padding(12.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(ride.sourceLabel(), fontWeight = FontWeight.Bold)
                Text("${if (ride.startTimeKnown) formatDate(ride.startEpochMs) else "Zeitpunkt unbekannt"} · ${if (ride.withoutMotor) "ohne Motor" else "mit Motor"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${formatDistance(ride.distanceMeters)} · ${formatDuration(ride.durationSeconds)} · ${ride.ascentMeters?.let { "${it.toInt()} hm" } ?: "— hm"}", style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RideDetailDialog(
    ride: Ride,
    onDismiss: () -> Unit,
    onMotorAssistanceChange: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    var confirmDelete by rememberSaveable(ride.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Fahrtdetails") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(if (ride.startTimeKnown) formatDate(ride.startEpochMs) else "Zeitpunkt nicht in der GPX-Datei enthalten", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                DetailLine("Quelle", ride.sourceLabel())
                DetailLine("Fahrrad", ride.bikeName)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Ohne Motorunterstützung", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        Text("Bestimmt, ob die Fahrt in deine Trainingssummen zählt.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    }
                    Switch(checked = ride.withoutMotor, onCheckedChange = onMotorAssistanceChange)
                }
                DetailLine(if (ride.distanceEstimated) "Distanz (aus GPS geschätzt)" else "Distanz", formatDistance(ride.distanceMeters))
                DetailLine("Fahrzeit", formatDuration(ride.durationSeconds))
                DetailLine("Bewegungszeit", formatDuration(ride.movingSeconds))
                DetailLine(
                    if (ride.ascentEstimated) "Höhenmeter (geschätzt)" else "Höhenmeter",
                    ride.ascentMeters?.let { "${it.toInt()} m" } ?: "Nicht vorhanden"
                )
                DetailLine("Ø Geschwindigkeit", ride.avgSpeedMps?.let { String.format(Locale.GERMANY, "%.1f km/h", it * 3.6) } ?: "Nicht vorhanden")
                DetailLine("Max. Geschwindigkeit", ride.maxSpeedMps?.let { String.format(Locale.GERMANY, "%.1f km/h", it * 3.6) } ?: "Nicht vorhanden")
                DetailLine("Ø Leistung", ride.avgPowerWatts?.let { "${it.toInt()} W" } ?: "Nicht vorhanden")
                DetailLine("Max. Leistung", ride.maxPowerWatts?.let { "${it.toInt()} W" } ?: "Nicht vorhanden")
                DetailLine("Ø Trittfrequenz", ride.avgCadenceRpm?.let { "${it.toInt()} rpm" } ?: "Nicht vorhanden")
                DetailLine("Max. Trittfrequenz", ride.maxCadenceRpm?.let { "${it.toInt()} rpm" } ?: "Nicht vorhanden")
                DetailLine("Ø Puls", ride.avgHeartRateBpm?.let { "${it.toInt()} bpm" } ?: "Nicht vorhanden")
                DetailLine("Max. Puls", ride.maxHeartRateBpm?.let { "${it.toInt()} bpm" } ?: "Nicht vorhanden")
                DetailLine("Kalorien", ride.caloriesKcal?.let { "${it.toInt()} kcal" } ?: "Nicht vorhanden")
                if (ride.isTargetClimbTest) DetailLine("Stopps am Zielanstieg", ride.climbStops?.toString() ?: "Nicht angegeben")
                DetailLine("Datenpunkte", "${ride.samples.size} Messungen · ${ride.route.size} GPS-Punkte")
                if (ride.samples.any { it.powerWatts != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Leistungsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.powerWatts }, "W")
                }
                if (ride.samples.any { it.heartRateBpm != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Pulsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.heartRateBpm }, "bpm")
                }
                if (ride.samples.any { it.speedMps != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Geschwindigkeitsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.speedMps?.times(3.6) }, "km/h")
                }
                if (ride.samples.any { it.cadenceRpm != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Trittfrequenzverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.cadenceRpm }, "rpm")
                }
                val sampleAltitudes = ride.samples.mapNotNull { it.altitudeMeters }
                val routeAltitudes = ride.route.mapNotNull { it.altitudeMeters }
                val altitudeValues = if (routeAltitudes.size > sampleAltitudes.size) routeAltitudes else sampleAltitudes
                if (altitudeValues.size >= 2) {
                    Spacer(Modifier.height(8.dp)); Text("Höhenverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(altitudeValues.map { it }, "m")
                }
                if (ride.route.size >= 2) {
                    Spacer(Modifier.height(8.dp)); Text("GPS-Streckenverlauf", fontWeight = FontWeight.Bold)
                    RoutePreview(ride.route)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } },
        dismissButton = { TextButton(onClick = { confirmDelete = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Löschen") } }
    )
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Fahrt löschen?") },
            text = { Text("Diese Fahrt wird aus BERGFORM auf diesem Handy entfernt.") },
            confirmButton = { TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Endgültig löschen") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Abbrechen") } }
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
    }
}

private fun downsampleSeries(values: List<Double?>, maxPoints: Int = 400): List<Double?> {
    if (values.size <= maxPoints) return values
    val bucketSize = kotlin.math.ceil(values.size.toDouble() / (maxPoints / 2.0)).toInt().coerceAtLeast(1)
    return values.chunked(bucketSize).flatMap { bucket ->
        val valid = bucket.mapIndexedNotNull { index, value ->
            value?.takeIf { it.isFinite() }?.let { index to it }
        }
        when {
            valid.isEmpty() -> listOf(null)
            valid.size == 1 -> listOf(valid.first().second)
            else -> {
                val low = valid.minBy { it.second }
                val high = valid.maxBy { it.second }
                listOf(low, high).sortedBy { it.first }.map { it.second }
            }
        }
    }
}

@Composable
private fun MiniChart(values: List<Double?>, unit: String) {
    val data = remember(values) { downsampleSeries(values) }
    val valid = data.filterNotNull().filter { it.isFinite() }
    if (valid.size < 2) return
    val minV = valid.minOrNull() ?: 0.0
    val maxV = valid.maxOrNull() ?: 0.0
    val span = (maxV - minV).coerceAtLeast(1.0)
    Column {
        val chartColor = MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(86.dp)) {
            val path = Path()
            var drawingSegment = false
            data.forEachIndexed { index, value ->
                if (value == null || !value.isFinite()) {
                    drawingSegment = false
                } else {
                    val x = size.width * index / (data.size - 1).toFloat()
                    val y = size.height - ((value - minV) / span).toFloat() * (size.height - 8f) - 4f
                    if (drawingSegment) path.lineTo(x, y) else path.moveTo(x, y)
                    drawingSegment = true
                }
            }
            drawPath(path, chartColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f, cap = StrokeCap.Round))
        }
        Text("${minV.toInt()}–${maxV.toInt()} $unit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RoutePreview(points: List<TrackPoint>) {
    val meanLatitude = points.map { it.latitude }.average()
    val longitudeScale = kotlin.math.cos(Math.toRadians(meanLatitude)).coerceAtLeast(0.01)
    val xValues = points.map { it.longitude * longitudeScale }
    val yValues = points.map { it.latitude }
    val minX = xValues.minOrNull() ?: 0.0
    val maxX = xValues.maxOrNull() ?: 0.0
    val minY = yValues.minOrNull() ?: 0.0
    val maxY = yValues.maxOrNull() ?: 0.0
    val spanX = (maxX - minX).coerceAtLeast(0.000001)
    val spanY = (maxY - minY).coerceAtLeast(0.000001)
    val routeColor = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(150.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp)).padding(12.dp)) {
        val inset = 8f
        val availableWidth = (size.width - inset * 2).coerceAtLeast(1f)
        val availableHeight = (size.height - inset * 2).coerceAtLeast(1f)
        val scale = minOf(availableWidth / spanX.toFloat(), availableHeight / spanY.toFloat())
        val drawnWidth = spanX.toFloat() * scale
        val drawnHeight = spanY.toFloat() * scale
        val offsetX = (size.width - drawnWidth) / 2f
        val offsetY = (size.height - drawnHeight) / 2f
        val path = Path()
        points.forEachIndexed { index, point ->
            val x = offsetX + (xValues[index] - minX).toFloat() * scale
            val y = size.height - offsetY - (yValues[index] - minY).toFloat() * scale
            if (index == 0 || point.segmentStart) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, routeColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 4f, cap = StrokeCap.Round))
    }
    Text("Schematische GPS-Spur (ohne Online-Karte)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SettingsScreen(themeMode: String, onThemeChange: (String) -> Unit, onHealthConnect: () -> Unit) {
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("Einstellungen", "Einfach, lokal und ohne Hintergrund-Sync") }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Darstellung", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))
                    listOf("system" to "Wie das Handy", "light" to "Hell", "dark" to "Dunkel").forEach { (value, label) ->
                        Row(Modifier.fillMaxWidth().clickable { onThemeChange(value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = themeMode == value, onClick = { onThemeChange(value) })
                            Text(label)
                        }
                    }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Datenquellen", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("FIT- und GPX-Dateien werden direkt auf diesem Gerät ausgewertet. Samsung-Health-Touren werden über Health Connect einzeln ausgewählt.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = onHealthConnect, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Favorite, null); Spacer(Modifier.width(8.dp)); Text("Samsung-Health-Touren auswählen")
                    }
                }
            }
        }
        item {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Datenschutz", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text("Keine Konten, kein Server und keine automatische Synchronisierung. Fahrten und Einstellungen liegen lokal in den App-Daten. Beim Öffnen des Imports wird nur die Liste deiner Radtouren geladen; Messwerte und GPS-Route werden erst für eine von dir ausgewählte Tour gelesen.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item { Text("BERGFORM · Version 1.1.1", Modifier.padding(22.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
    }
}

private fun Ride.sourceLabel(): String = source.split(" + ")
    .map { it.substringBefore(" · ") }
    .distinct()
    .joinToString(" + ")

private fun formatDistance(meters: Double?): String = meters?.let { String.format(Locale.GERMANY, "%.2f km", it / 1000.0) } ?: "— km"
private fun formatDuration(seconds: Double?): String {
    if (seconds == null || seconds <= 0) return "—"
    val total = seconds.toLong(); val h = total / 3600; val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "${h} h ${m} min" else if (m > 0) "$m min ${s} s" else "$s s"
}
private fun formatDate(epochMs: Long): String = SimpleDateFormat("dd.MM.yyyy · HH:mm", Locale.GERMANY).format(Date(epochMs))
