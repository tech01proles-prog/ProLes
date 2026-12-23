package com.example.prolestimesheet.ui.screens

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.EventNote
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.BeachAccess
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Train
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.prolestimesheet.model.DayOff
import com.example.prolestimesheet.model.Project
import com.example.prolestimesheet.model.TimeEntry
import com.example.prolestimesheet.model.VacationPeriod
import com.example.prolestimesheet.ui.viewmodel.TimesheetViewModel
import com.example.prolestimesheet.ui.theme.*
import kotlinx.datetime.Clock
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import androidx.compose.ui.graphics.RectangleShape
import android.content.ContentValues

import android.provider.MediaStore

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimesheetScreen(
    viewModel: TimesheetViewModel,
    showVacationDialog: Boolean = false,
    onVacationDialogDismissed: () -> Unit = {},
    onRequestVacation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val projects by viewModel.projects.collectAsState()
    val selectedDate by viewModel.selectedDate.collectAsState()
    val entries by viewModel.entries.collectAsState()
    val vacations by viewModel.vacations.collectAsState()
    val user by viewModel.user.collectAsState()
    val dayOffs by viewModel.dayOffs.collectAsState()
    val expenses by viewModel.expenses.collectAsState()
    val employees by viewModel.employees.collectAsState()
    val trips by viewModel.trips.collectAsState()

    var currentMonth by remember { mutableStateOf(YearMonth.of(selectedDate.year, selectedDate.monthNumber)) }
    LaunchedEffect(selectedDate) { currentMonth = YearMonth.of(selectedDate.year, selectedDate.monthNumber) }

    var selectedProject by remember { mutableStateOf<Project?>(null) }
    var selectedSubprojectId by remember { mutableStateOf<String?>(null) }
    var selectedSubprojectName by remember { mutableStateOf("") }
    var showSubprojectDropdown by remember { mutableStateOf(false) }
    var hours by remember { mutableStateOf("") }
    var comment by remember { mutableStateOf("") }
    var workType by remember { mutableStateOf("PRODUCTION") }
    var isRoad by remember { mutableStateOf(false) }
    var totalH by remember { mutableStateOf("") }
    var showProjectDropdown by remember { mutableStateOf(false) }
    var showHoursDialog by remember { mutableStateOf(false) }
    var showExpenseDialog by remember { mutableStateOf(false) }
    var showTripDialog by remember { mutableStateOf(false) }
    var showIncomeDialog by remember { mutableStateOf(false) }


    val dayEntries = remember(entries, selectedDate, user?.id) {
        entries.filter { it.date == selectedDate && it.userId == user?.id }
    }
    val isOnVacation = remember(vacations, selectedDate) {
        vacations.any { v -> selectedDate >= v.start && selectedDate <= v.end }
    }

    LaunchedEffect(selectedDate, dayEntries) {
        totalH = (dayEntries.sumOf { it.hours.toDouble() }).toString()
    }

    fun clearAll() {
        selectedProject = null
        selectedSubprojectId = null
        selectedSubprojectName = ""
        showSubprojectDropdown = false
        hours = ""
        comment = ""
        workType = "PRODUCTION"
        isRoad = false
        totalH = ""
    }

    // 🆕 Определяем выходные (суббота/воскресенье) и пользовательские dayOff
    val isWeekend = selectedDate.dayOfWeek == DayOfWeek.SATURDAY ||
            selectedDate.dayOfWeek == DayOfWeek.SUNDAY
    val isUserDayOff = dayOffs.any { it.date == selectedDate && it.userId == user?.id }

    // Инвертированная логика:
    // - Будний день + запись в day_offs = выходной
    // - Выходной (сб/вс) + запись в day_offs = РАБОЧИЙ (исключение)
    val isCurrentlyDayOff = if (isWeekend) !isUserDayOff else isUserDayOff

    fun createCameraUri(): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "receipt_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Proles")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    Scaffold(
        modifier = modifier,
        containerColor = ProlesCanvas,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Табель", style = MaterialTheme.typography.titleLarge)
                        Text(
                            user?.firstName?.ifBlank { "Гость" } ?: "Гость",
                            style = MaterialTheme.typography.labelSmall,
                            color = ProlesMuted
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRequestVacation) {
                        Icon(
                            Icons.Default.BeachAccess,
                            contentDescription = "Оформить отпуск",
                            tint = if (isOnVacation) ProlesSecondary else ProlesMuted
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ProlesCanvas,
                    scrolledContainerColor = ProlesCanvas
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            ProlesCard(shape = RoundedCornerShape(20.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { currentMonth = currentMonth.minusMonths(1) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад")
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "%s %d".format(
                                currentMonth.month.getDisplayName(TextStyle.FULL_STANDALONE, Locale("ru")),
                                currentMonth.year
                            ),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            "Нажмите на день, чтобы открыть запись",
                            style = MaterialTheme.typography.labelSmall,
                            color = ProlesMuted
                        )
                    }
                    IconButton(onClick = { currentMonth = currentMonth.plusMonths(1) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, "Вперёд")
                    }
                }
                Spacer(Modifier.height(8.dp))
                CalendarGrid(
                    month = currentMonth,
                    selectedDate = selectedDate,
                    entries = entries,
                    vacations = vacations,
                    dayOffs = dayOffs,
                    userId = user?.id ?: "",
                    onDateSelected = { viewModel.selectDate(it) }
                )
            }

            Spacer(Modifier.height(2.dp))

            ProlesCard(
                onClick = if (!isOnVacation) ({ if (selectedProject == null) showProjectDropdown = true else showHoursDialog = true }) else null,
                containerColor = ProlesSurface
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProlesIconBadge(Icons.Default.Folder, ProlesSecondary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Текущий объект / проект", style = MaterialTheme.typography.labelSmall, color = ProlesMuted)
                        Text(
                            selectedProject?.name ?: "Добавить часы",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (selectedProject != null) {
                            Text(
                                selectedSubprojectName.ifBlank { "Без подпроекта" },
                                style = MaterialTheme.typography.bodySmall,
                                color = ProlesMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Icon(Icons.Default.ExpandMore, null, tint = ProlesMuted)
                }
            }

            if (selectedProject?.subprojects?.any { it.isActive } == true) {
                FilterChip(
                    selected = selectedSubprojectId != null,
                    onClick = { showSubprojectDropdown = true },
                    label = {
                        Text(selectedSubprojectName.ifBlank { "Без подпроекта" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leadingIcon = {
                        Icon(Icons.Default.Folder, null, modifier = Modifier.size(16.dp))
                    }
                )
            }

            Text("Действия", style = MaterialTheme.typography.titleSmall, color = ProlesMuted)

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TimesheetActionTile(
                        modifier = Modifier.weight(1f),
                        icon = Icons.AutoMirrored.Filled.TrendingUp,
                        title = "Доход",
                        subtitle = "Поступление",
                        tint = ProlesSecondary,
                        onClick = { showIncomeDialog = true }
                    )
                    TimesheetActionTile(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.Train,
                        title = "Командировка",
                        subtitle = "Добавить поездку",
                        tint = ProlesPrimary,
                        enabled = !isOnVacation,
                        onClick = { showTripDialog = true }
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TimesheetActionTile(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.Receipt,
                        title = "Расход",
                        subtitle = "Добавить расход",
                        tint = ProlesExpense,
                        onClick = { showExpenseDialog = true }
                    )
                    TimesheetActionTile(
                        modifier = Modifier.weight(1f),
                        icon = Icons.AutoMirrored.Filled.EventNote,
                        title = if (isCurrentlyDayOff) "Рабочий" else "Выходной",
                        subtitle = if (isCurrentlyDayOff) "Вернуть день" else "Отметить отгул",
                        tint = Color(0xFFF59E0B),
                        enabled = !isOnVacation,
                        onClick = { viewModel.toggleDayOff(selectedDate) }
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            // 📋 Сводка за день — раздел 1: Проекты
            Text("📋 Проекты", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))

            val projectEntries = dayEntries.filter { it.hours > 0f }
            if (projectEntries.isEmpty()) {
                Text(
                    "Нет записей по проектам",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                projectEntries.forEach { entry ->
                    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.projectName.ifBlank { entry.projectId },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (entry.isRoad) {
                                        Text(
                                            "Дорога",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFB45309),
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    } else {
                                        Text(
                                            if (entry.workType == "SHOREMONTAGE") "Шефмонтаж" else "Производство",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${"%.1f".format(entry.hours)} ч",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(8.dp))
                                IconButton(
                                    onClick = { viewModel.deleteEntry(entry.id) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Удалить",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // 💰 Сводка за день — раздел 2: Расходы
            Text("💰 Расходы", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))

            val dayExpenses = expenses.filter { it.date == selectedDate && it.userId == user?.id }
            if (dayExpenses.isEmpty()) {
                Text(
                    "Расходов нет",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                dayExpenses.forEach { expense ->
                    val bgColor = if (expense.hasReceiptPhoto) Color(0xFFE8F5E9) else Color(
                        0xFFFFEBEE
                    )
                    val typeLabel = if (expense.type == "ROAD") "🚗" else "📦"

                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        colors = CardDefaults.cardColors(containerColor = bgColor),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // 📦 Тип расхода (иконка)
                            Text(
                                typeLabel,
                                fontSize = 14.sp,
                                modifier = Modifier.width(20.dp),
                                textAlign = TextAlign.Center
                            )

                            // 📋 Проект + Название (в столбик, компактно)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    expense.projectName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (expense.type == "ROAD") "Дорога" else expense.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            // 💰 Сумма
                            Text(
                                "${"%.0f".format(expense.amount)} ${expense.currency}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.width(70.dp),
                                textAlign = TextAlign.End
                            )

                            // 🗑 Удалить
                            IconButton(
                                onClick = { viewModel.removeExpense(expense.id) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    "Удалить",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            // 💵 Сводка за день — раздел 3: Доходы
            Text("💵 Доходы", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))

            val incomes by viewModel.incomes.collectAsState()
            val dayIncomes = incomes.filter { it.date == selectedDate && it.userId == user?.id }

            if (dayIncomes.isEmpty()) {
                Text(
                    "Доходов нет",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                dayIncomes.forEach { income ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9)),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("💵", fontSize = 14.sp, modifier = Modifier.width(20.dp), textAlign = TextAlign.Center)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    income.projectName.ifBlank { "Без проекта" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    income.name.ifBlank { "Доход" },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                "${"%.0f".format(income.amount)} ${income.currency}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF2E7D32),
                                modifier = Modifier.width(70.dp),
                                textAlign = TextAlign.End
                            )
                            IconButton(
                                onClick = { viewModel.removeIncome(income.id) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Default.Delete, "Удалить", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showHoursDialog && selectedProject != null) {
        val currentTotalHours = totalH.toDoubleOrNull() ?: 0.0
        val enteredHours = hours.toFloatOrNull() ?: 0f
        val hoursValid = enteredHours > 0f && enteredHours <= 24f &&
                currentTotalHours + enteredHours <= 24.0

        AlertDialog(
            onDismissRequest = { showHoursDialog = false },
            icon = {
                Surface(shape = RoundedCornerShape(16.dp), color = ProlesPrimarySoft) {
                    Icon(Icons.Default.AccessTime, contentDescription = null, tint = ProlesPrimary, modifier = Modifier.padding(10.dp).size(24.dp))
                }
            },
            title = { Text("Добавить часы", style = MaterialTheme.typography.headlineSmall) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(shape = RoundedCornerShape(16.dp), color = ProlesSecondarySoft) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ProlesIconBadge(Icons.Default.Folder, ProlesSecondary, size = 34.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(selectedProject!!.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(selectedSubprojectName.ifBlank { "Без подпроекта" }, style = MaterialTheme.typography.labelSmall, color = ProlesMuted)
                            }
                        }
                    }

                    if (selectedProject!!.subprojects.any { it.isActive }) {
                        OutlinedButton(
                            onClick = { showHoursDialog = false; showSubprojectDropdown = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(selectedSubprojectName.ifBlank { "Выбрать подпроект" })
                        }
                    }

                    OutlinedTextField(
                        value = hours,
                        onValueChange = {
                            if (it.isEmpty() || it.all { ch -> ch.isDigit() || ch == '.' || ch == ',' }) {
                                hours = it.replace(',', '.')
                            }
                        },
                        label = { Text("Количество часов") },
                        placeholder = { Text("Например, 8") },
                        supportingText = {
                            Text("${"%.1f".format(currentTotalHours + enteredHours)} / 24 ч", color = if (hoursValid || hours.isBlank()) ProlesMuted else ProlesExpense)
                        },
                        isError = hours.isNotBlank() && !hoursValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Text("Вид работы", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            modifier = Modifier.weight(1f),
                            selected = !isRoad && workType == "SHOREMONTAGE",
                            onClick = {
                                workType = "SHOREMONTAGE"
                                isRoad = false
                            },
                            label = {
                                Text("Шефмонтаж", fontSize = 11.sp, maxLines = 2, textAlign = TextAlign.Center)
                            }
                        )
                        FilterChip(
                            modifier = Modifier.weight(1f),
                            selected = !isRoad && workType == "PRODUCTION",
                            onClick = {
                                workType = "PRODUCTION"
                                isRoad = false
                            },
                            label = {
                                Text("Производство", fontSize = 11.sp, maxLines = 2, textAlign = TextAlign.Center)
                            }
                        )
                        FilterChip(
                            modifier = Modifier.weight(1f),
                            selected = isRoad,
                            onClick = { isRoad = true },
                            label = {
                                Text("Дорога", fontSize = 11.sp, maxLines = 1, textAlign = TextAlign.Center)
                            }
                        )
                    }
                    if (isRoad) {
                        Text(
                            "За эту дату будет начислена дневная ставка дороги.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ProlesMuted
                        )
                    }

                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it },
                        label = { Text("Комментарий") },
                        placeholder = { Text("Кратко опишите работу") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3
                    )

                    Text("Дата: ${"%02d.%02d.%04d".format(selectedDate.dayOfMonth, selectedDate.monthNumber, selectedDate.year)}", style = MaterialTheme.typography.labelMedium, color = ProlesMuted)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (selectedProject != null && hoursValid) {
                            val result = viewModel.addEntry(
                                selectedProject!!.id,
                                selectedProject!!.name,
                                enteredHours,
                                viewModel.getWorkCountry(selectedDate),
                                comment,
                                selectedSubprojectId,
                                selectedSubprojectName,
                                workType,
                                isRoad
                            )
                            if (result is TimesheetViewModel.AddEntryResult.Error) {
                                Toast.makeText(context, "❌ ${result.message}", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(context, "✅ Часы добавлены", Toast.LENGTH_SHORT).show()
                                showHoursDialog = false
                                clearAll()
                            }
                        }
                    },
                    enabled = hoursValid
                ) { Text("Добавить") }
            },
            dismissButton = {
                TextButton(onClick = { showHoursDialog = false }) { Text("Отмена") }
            },
            shape = RoundedCornerShape(28.dp),
            containerColor = ProlesSurface,
            iconContentColor = ProlesPrimary,
            titleContentColor = ProlesText,
            textContentColor = ProlesRestText,
            tonalElevation = 8.dp
        )
    }

    // 📁 Красивый диалог выбора проекта (вместо DropdownMenu)
    if (showProjectDropdown) {
        AlertDialog(
            onDismissRequest = { showProjectDropdown = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Folder,
                        null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Выберите проект", style = MaterialTheme.typography.titleLarge)
                }
            },
            text = {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val activeProjects = projects.filter { it.isActive && it.name != "ДРУГОЕ" }
                    if (activeProjects.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "Нет активных проектов",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        items(activeProjects) { proj ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedProject = proj
                                        selectedSubprojectId = null
                                        selectedSubprojectName = ""
                                        showProjectDropdown = false
                                        showHoursDialog = true
                                    }
                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .background(
                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
                                            shape = MaterialTheme.shapes.small
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Folder,
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        proj.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    // Подсказка: клиент/город, если есть
                                    val subtitle = buildList {
                                        if (!proj.client.isNullOrBlank()) add(proj.client)
                                        if (!proj.location.isNullOrBlank()) add(proj.location)
                                    }.joinToString(" • ")
                                    if (subtitle.isNotBlank()) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                // Галочка, если это текущий выбранный проект
                                if (selectedProject?.id == proj.id) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        "Выбран",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showProjectDropdown = false }) {
                    Text("Отмена")
                }
            }
        )
    }

    if (showSubprojectDropdown) {
        AlertDialog(
            onDismissRequest = { showSubprojectDropdown = false },
            title = { Text("Выберите подпроект") },
            text = {
                LazyColumn {
                    item {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                selectedSubprojectId = null
                                selectedSubprojectName = ""
                                showSubprojectDropdown = false
                            }.padding(vertical = 12.dp)
                        ) { Text("Без подпроекта") }
                    }
                    items(selectedProject?.subprojects?.filter { it.isActive }.orEmpty()) { sub ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                selectedSubprojectId = sub.id
                                selectedSubprojectName = sub.name
                                showSubprojectDropdown = false
                            }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(sub.name)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showSubprojectDropdown = false }) { Text("Отмена") }
            }
        )
    }

    // 🏖 Диалог отпуска
    if (showVacationDialog) {
        VacationPickerDialog(
            existingVacations = vacations,
            onDismiss = onVacationDialogDismissed,
            onConfirm = { start, end ->
                viewModel.addVacation(start, end)
                onVacationDialogDismissed()
            }
        )
    }

    // 🚆 Диалог командировки
    if (showTripDialog) {
        TripDialog(
            trip = null,
            userId = user?.id ?: "",
            userName = user?.name ?: "Вы",  // 🆕 ДОБАВЛЕНО
            employees = employees,
            projects = projects,
            allTrips = trips,
            onDismiss = { showTripDialog = false },
            onConfirm = { newTrip ->
                viewModel.addBusinessTrip(newTrip)
                showTripDialog = false
            }
        )
    }

    // 💰 Единый диалог расходов с переключателем типа
    if (showExpenseDialog) {
        var expenseType by remember { mutableStateOf("ROAD") }
        var amount by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        var currency by remember { mutableStateOf("RUB") }
        var comment by remember { mutableStateOf("") }
        
        // 🆕 Состояния для смены проекта в диалоге
        var dialogProjectId by remember { mutableStateOf<String?>(selectedProject?.id) }
        var dialogProjectName by remember { mutableStateOf(selectedProject?.name ?: "Без проекта") }
        var dialogSubprojectId by remember { mutableStateOf<String?>(null) }
        var dialogSubprojectName by remember { mutableStateOf("") }
        var showProjectPicker by remember { mutableStateOf(false) }
        var showExpenseSubprojectPicker by remember { mutableStateOf(false) }
        
        var expenseCategory by remember { mutableStateOf("WITH_RECEIPT") }
        var expenseSubcategory by remember { mutableStateOf<String?>(null) }
        var showExpenseCategoryPicker by remember { mutableStateOf(false) }

        // 📸 Состояния для загрузки фото/файлов чека (поддержка нескольких файлов)
        var currentPhotoExpenseId by remember { mutableStateOf<String?>(null) }
        val tempExpenseId = remember { "temp_expense_${System.currentTimeMillis()}" }
        var showPhotoSourceDialog by remember { mutableStateOf(false) }
        var uploadingPhoto by remember { mutableStateOf(false) }
        
        // Наблюдаем за количеством прикреплённых файлов
        val pendingFilesCount by viewModel.pendingExpenseFiles.collectAsState(initial = emptyMap())
        val currentPendingFiles = pendingFilesCount[tempExpenseId] ?: emptyList()

        var cameraUri by remember { mutableStateOf<Uri?>(null) }

        // 📷 Лаунчер камеры (для одного фото)
        val cameraLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.TakePicture()
        ) { success ->
            val uri = cameraUri
            val expenseId = currentPhotoExpenseId
            cameraUri = null
            currentPhotoExpenseId = null
            if (success && uri != null && expenseId != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    context.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }, null, null)
                }
                viewModel.addPendingExpenseFile(
                    tempId = tempExpenseId,
                    uri = uri,
                    isPhoto = true,
                    fileName = "receipt_${System.currentTimeMillis()}.jpg",
                    mimeType = context.contentResolver.getType(uri) ?: "image/jpeg"
                )
                uploadingPhoto = false
            } else {
                uri?.let { context.contentResolver.delete(it, null, null) }
                Toast.makeText(context, "Съёмка отменена", Toast.LENGTH_SHORT).show()
                uploadingPhoto = false
            }
        }
        // 🖼️ Лаунчер галереи для нескольких фото (Android 13+)
        val multiplePhotoPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10)
        ) { uris ->
            val expenseId = currentPhotoExpenseId
            currentPhotoExpenseId = null
            if (uris.isNotEmpty() && expenseId != null) {
                // Сохраняем все выбранные фото во временное хранилище
                uris.forEach { uri ->
                    val mimeType = context.contentResolver.getType(uri) ?: "image/*"
                    viewModel.addPendingExpenseFile(
                        tempId = tempExpenseId,
                        uri = uri,
                        isPhoto = true,
                        fileName = run {
                            var result: String? = null
                            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (cursor.moveToFirst() && index >= 0) result = cursor.getString(index)
                            }
                            result ?: ("photo_" + System.currentTimeMillis())
                        },
                        mimeType = mimeType
                    )
                }
                uploadingPhoto = false
            } else {
                uploadingPhoto = false
            }
        }

        // 📎 Лаунчер для выбора любых файлов (документы, PDF и т.д.)
        val documentPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetMultipleContents()
        ) { uris ->
            val expenseId = currentPhotoExpenseId
            currentPhotoExpenseId = null
            if (uris.isNotEmpty() && expenseId != null) {
                // Сохраняем все выбранные файлы во временное хранилище
                uris.forEach { uri ->
                    // Пытаемся определить тип файла
                    val isPhoto = try {
                        val mimeType = context.contentResolver.getType(uri)
                        mimeType?.startsWith("image/") ?: false
                    } catch (e: Exception) {
                        false
                    }
                    val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val fileName = context.contentResolver.query(
                        uri,
                        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
                    } ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                        ?: "attachment_" + System.currentTimeMillis()
                    viewModel.addPendingExpenseFile(
                        tempId = tempExpenseId,
                        uri = uri,
                        isPhoto = isPhoto,
                        fileName = fileName,
                        mimeType = mimeType
                    )
                }
                uploadingPhoto = false
            } else {
                uploadingPhoto = false
            }
        }

        // 🖼️ Fallback для старых Android (< 13) - выбор одного изображения
        val legacyGalleryLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent()
        ) { uri ->
            val expenseId = currentPhotoExpenseId
            currentPhotoExpenseId = null
            if (uri != null && expenseId != null) {
                // Сохраняем файл во временное хранилище
                val isPhoto = try {
                    val mimeType = context.contentResolver.getType(uri)
                    mimeType?.startsWith("image/") ?: false
                } catch (e: Exception) {
                    false
                }
                val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
                val fileName = context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
                } ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                    ?: "attachment_" + System.currentTimeMillis()
                viewModel.addPendingExpenseFile(
                    tempId = tempExpenseId,
                    uri = uri,
                    isPhoto = isPhoto,
                    fileName = fileName,
                    mimeType = mimeType
                )
                uploadingPhoto = false
            } else {
                Toast.makeText(context, "❌ Не удалось загрузить файл", Toast.LENGTH_SHORT).show()
                uploadingPhoto = false
            }
        }


        AlertDialog(
            onDismissRequest = { showExpenseDialog = false },
            icon = {
                Surface(shape = RoundedCornerShape(16.dp), color = ProlesExpenseSoft) {
                    Icon(Icons.Default.Receipt, null, tint = ProlesExpense, modifier = Modifier.padding(10.dp).size(24.dp))
                }
            },
            title = {
                Text(
                    if (expenseType == "ROAD") "Расход на дорогу" else "Прочий расход",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 🔀 Переключатель типа расхода
                    Text("Тип расхода", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = expenseType == "ROAD",
                            onClick = { expenseType = "ROAD" },
                            label = { Text("Дорога") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = expenseType == "OTHER",
                            onClick = { expenseType = "OTHER" },
                            label = { Text("Другое") },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // 🆕 Поле проекта с возможностью смены
                    OutlinedButton(
                        onClick = { showProjectPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(dialogProjectName.ifBlank { "Выберите проект" })
                    }
                    if (dialogProjectId != null) {
                        OutlinedButton(
                            onClick = { showExpenseSubprojectPicker = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(dialogSubprojectName.ifBlank { "Без подпроекта" })
                        }
                    }
                    
                    // 🔹 Выбор надкатегории расхода
                    OutlinedButton(
                        onClick = { showExpenseCategoryPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (expenseCategory == "WITHOUT_RECEIPT") "Без чека" else "С чеком"
                        )
                    }
                    
                    // 🆕 Плавная анимация поля "Название расхода"
                    AnimatedContent(
                        targetState = expenseType,
                        transitionSpec = {
                            fadeIn(animationSpec = tween(300)) togetherWith
                                    fadeOut(animationSpec = tween(200))
                        },
                        label = "expenseTypeAnimation"
                    ) { type ->
                        if (type == "OTHER") {
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it },
                                label = { Text("Название расхода") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                        }
                    }

                    // 💵 Сумма + Валюта
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = amount,
                            onValueChange = {
                                if (it.isEmpty() || it.all { c -> c.isDigit() || c == '.' || c == ',' }) {
                                    amount = it.replace(',', '.')
                                }
                            },
                            label = { Text("Сумма") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(2f),
                            singleLine = true
                        )

                        var curExpanded by remember { mutableStateOf(false) }
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { curExpanded = true },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(currency) }
                            DropdownMenu(
                                expanded = curExpanded,
                                onDismissRequest = { curExpanded = false }
                            ) {
                                listOf("RUB", "BYN", "USD", "EUR").forEach { cur ->
                                    DropdownMenuItem(
                                        text = { Text(cur) },
                                        onClick = {
                                            currency = cur
                                            curExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (expenseCategory == "WITH_RECEIPT") {
                    // 📸 Кнопки добавления фото/файлов чека (поддержка нескольких файлов)
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                        ) {
                            Text("Прикрепить файлы чека", style = MaterialTheme.typography.labelMedium)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (uploadingPhoto) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text("Загрузка...", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                } else {
                                    OutlinedButton(
                                        onClick = {
                                            currentPhotoExpenseId = tempExpenseId
                                            showPhotoSourceDialog = true
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.CameraAlt, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Фото")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            currentPhotoExpenseId = tempExpenseId
                                            multiplePhotoPickerLauncher.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            )
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.PhotoLibrary, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Галерея")
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    currentPhotoExpenseId = tempExpenseId
                                    documentPickerLauncher.launch("*/*")
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !uploadingPhoto
                            ) {
                                Icon(Icons.Default.AttachFile, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Прикрепить документы (PDF, DOC и др.)")
                            }
                            if (currentPendingFiles.isNotEmpty()) {
                                Text("Прикреплено файлов: ${currentPendingFiles.size}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
    
    
                    }

                    // 🔽 Поле комментария
                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it },
                        label = { Text("Комментарий (опционально)") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        singleLine = false
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (amount.isNotEmpty()) {
                            val isOtherValid = expenseType == "ROAD" || name.isNotBlank()
                            if (isOtherValid) {
                                viewModel.addExpense(
                                    projectId = dialogProjectId,
                                    projectName = dialogProjectName,
                                    subprojectId = dialogSubprojectId,
                                    subprojectName = dialogSubprojectName,
                                    date = selectedDate,
                                    type = expenseType,
                                    name = if (expenseType == "OTHER") name else "",
                                    amount = amount.toDouble(),
                                    currency = currency,
                                    comment = comment,
                                    category = expenseCategory,
                                    subcategory = expenseSubcategory,
                                    tempId = if (expenseCategory == "WITH_RECEIPT") tempExpenseId else null,
                                    context = context
                                )
                                showExpenseDialog = false
                            }
                        }
                    },
                    enabled = amount.isNotEmpty() && (expenseType == "ROAD" || name.isNotBlank()),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ProlesPrimary,
                        contentColor = Color.White
                    )
                ) { Text("Сохранить расход") }
            },
            dismissButton = {
                TextButton(onClick = { showExpenseDialog = false }) { Text("Отмена") }
            }
        )
        
        // 📂 Диалог выбора надкатегории расхода
        if (showExpenseCategoryPicker) {
            AlertDialog(
                onDismissRequest = { showExpenseCategoryPicker = false },
                title = { Text("Выберите категорию расхода") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    expenseCategory = "WITH_RECEIPT"
                                    expenseSubcategory = null
                                    showExpenseCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("🧾 С чеком — можно прикрепить чек", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    expenseCategory = "WITHOUT_RECEIPT"
                                    expenseSubcategory = null
                                    viewModel.clearPendingExpenseFiles(tempExpenseId)
                                    showExpenseCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("🚫 Без чека — прикрепление запрещено", style = MaterialTheme.typography.bodyMedium) }
                        }

                    }
                },
                confirmButton = {}
            )
        }

        // 📸 Диалог выбора источника фото (упрощённый - только камера)
        if (showPhotoSourceDialog) {
            AlertDialog(
                onDismissRequest = { showPhotoSourceDialog = false },
                title = { Text("Добавить фото чека") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                showPhotoSourceDialog = false
                                uploadingPhoto = true
                                cameraUri = createCameraUri()
                                if (cameraUri != null) cameraLauncher.launch(cameraUri) else { uploadingPhoto = false; Toast.makeText(context, "❌ Не удалось подготовить камеру", Toast.LENGTH_SHORT).show() }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.CameraAlt, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("📷 Сделать фото")
                        }
                        Text("Для выбора нескольких фото или документов используйте кнопки в основном диалоге", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showPhotoSourceDialog = false }) {
                        Text("Отмена")
                    }
                }
            )
        }

        // 🆕 Диалог выбора проекта
        if (showProjectPicker) {
            AlertDialog(
                onDismissRequest = { showProjectPicker = false },
                title = { Text("Выберите проект") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    dialogProjectId = null
                                    dialogProjectName = "Без проекта"
                                    dialogSubprojectId = null
                                    dialogSubprojectName = ""
                                    showProjectPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("Без проекта", style = MaterialTheme.typography.bodyMedium) }
                        }
                        items(projects.filter { it.isActive }) { proj ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        dialogProjectId = proj.id
                                        dialogProjectName = proj.name
                                        dialogSubprojectId = null
                                        dialogSubprojectName = ""
                                        showProjectPicker = false
                                    }
                                    .padding(vertical = 12.dp)
                            ) {
                                Text(proj.name, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                },
                confirmButton = {}
            )
        }

        if (showExpenseSubprojectPicker) {
            AlertDialog(
                onDismissRequest = { showExpenseSubprojectPicker = false },
                title = { Text("Выберите подпроект") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    dialogSubprojectId = null
                                    dialogSubprojectName = ""
                                    showExpenseSubprojectPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("Без подпроекта") }
                        }
                        items(
                            projects.firstOrNull { it.id == dialogProjectId }?.subprojects?.filter { it.isActive }.orEmpty()
                        ) { sub ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    dialogSubprojectId = sub.id
                                    dialogSubprojectName = sub.name
                                    showExpenseSubprojectPicker = false
                                }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(sub.name)
                            }
                        }
                    }
                },
                confirmButton = {}
            )
        }
    }    // 💵 Диалог добавления дохода
    if (showIncomeDialog) {
        var incomeName by remember { mutableStateOf("") }
        var incomeAmount by remember { mutableStateOf("") }
        var incomeCurrency by remember { mutableStateOf("RUB") }
        var incomeProjectId by remember { mutableStateOf<String?>(null) }
        var incomeProjectName by remember { mutableStateOf("Без проекта") }
        var incomeSubprojectId by remember { mutableStateOf<String?>(null) }
        var incomeSubprojectName by remember { mutableStateOf("") }
        var showIncomeProjectPicker by remember { mutableStateOf(false) }
        var showIncomeSubprojectPicker by remember { mutableStateOf(false) }
        
        // 🆕 Поля для типа, категории и подкатегории дохода
        var incomeType by remember { mutableStateOf("HOUSEHOLD") }
        var incomeCategory by remember { mutableStateOf("SALARY") }
        var incomeSubcategory by remember { mutableStateOf<String?>(null) }
        var showIncomeTypePicker by remember { mutableStateOf(false) }
        var showIncomeCategoryPicker by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showIncomeDialog = false },
            icon = {
                Surface(shape = RoundedCornerShape(16.dp), color = ProlesSecondarySoft) {
                    Icon(Icons.AutoMirrored.Filled.TrendingUp, null, tint = ProlesSecondary, modifier = Modifier.padding(10.dp).size(24.dp))
                }
            },
            title = { Text("Новый доход") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = { showIncomeProjectPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Folder, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(incomeProjectName)
                    }
                    if (incomeProjectId != null) {
                        OutlinedButton(
                            onClick = { showIncomeSubprojectPicker = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Folder, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(incomeSubprojectName.ifBlank { "Без подпроекта" })
                        }
                    }
                    
                    // 🔹 Выбор типа дохода
                    OutlinedButton(
                        onClick = { showIncomeTypePicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            incomeTypeLabel(incomeType)
                        )
                    }
                    
                    // 🔹 Выбор надкатегории
                    OutlinedButton(
                        onClick = { showIncomeCategoryPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Folder, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when (incomeCategory) {
                                "SALARY" -> "💰 Зарплата"
                                "BONUS" -> "🎁 Бонус"
                                "GIFT" -> "🎄 Подарок"
                                "OTHER" -> "📦 Прочее"
                                else -> incomeCategory
                            }
                        )
                    }

                    OutlinedTextField(
                        value = incomeName,
                        onValueChange = { incomeName = it },
                        label = { Text("Название (опционально)") },
                        placeholder = { Text("Например: Аванс, Премия") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = incomeAmount,
                            onValueChange = { if (it.isEmpty() || it.all { c -> c.isDigit() || c == '.' || c == ',' }) incomeAmount = it.replace(',', '.') },
                            label = { Text("Сумма") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(2f),
                            singleLine = true
                        )
                        var curExp by remember { mutableStateOf(false) }
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(onClick = { curExp = true }, modifier = Modifier.fillMaxWidth()) { Text(incomeCurrency) }
                            DropdownMenu(expanded = curExp, onDismissRequest = { curExp = false }) {
                                listOf("RUB", "BYN", "USD", "EUR").forEach { cur ->
                                    DropdownMenuItem(text = { Text(cur) }, onClick = { incomeCurrency = cur; curExp = false })
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val amount = incomeAmount.toDoubleOrNull() ?: 0.0
                        if (amount > 0) {
                            viewModel.addIncome(
                                projectId = incomeProjectId,
                                projectName = incomeProjectName,
                                date = selectedDate,
                                name = incomeName.ifBlank { incomeTypeLabel(incomeType) },
                                amount = amount,
                                currency = incomeCurrency,
                                type = incomeType,
                                category = incomeCategory,
                                subcategory = incomeType,
                                subprojectId = incomeSubprojectId,
                                subprojectName = incomeSubprojectName
                            )
                            showIncomeDialog = false
                        }
                    },
                    enabled = (incomeAmount.toDoubleOrNull() ?: 0.0) > 0
                ) { Text("Добавить") }
            },
            dismissButton = { TextButton(onClick = { showIncomeDialog = false }) { Text("Отмена") } },
            shape = RoundedCornerShape(28.dp),
            containerColor = ProlesSurface,
            iconContentColor = ProlesSecondary,
            titleContentColor = ProlesText,
            textContentColor = ProlesRestText,
            tonalElevation = 8.dp
        )

        // 📋 Диалог выбора типа дохода
        if (showIncomeTypePicker) {
            AlertDialog(
                onDismissRequest = { showIncomeTypePicker = false },
                title = { Text("Выберите тип дохода") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeType = "HOUSEHOLD"
                                    showIncomeTypePicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("🏠 Хоз.нужды", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeType = "CARD"
                                    showIncomeTypePicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("💳 По карте", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeType = "CASH"
                                    showIncomeTypePicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("💵 Наличными", style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                },
                confirmButton = {}
            )
        }
        
        // 📂 Диалог выбора надкатегории дохода
        if (showIncomeCategoryPicker) {
            AlertDialog(
                onDismissRequest = { showIncomeCategoryPicker = false },
                title = { Text("Выберите категорию дохода") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeCategory = "SALARY"
                                    incomeSubcategory = null
                                    showIncomeCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("💰 Зарплата", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeCategory = "BONUS"
                                    incomeSubcategory = null
                                    showIncomeCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("🎁 Бонус", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeCategory = "GIFT"
                                    incomeSubcategory = null
                                    showIncomeCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("🎄 Подарок", style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeCategory = "OTHER"
                                    incomeSubcategory = null
                                    showIncomeCategoryPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("📦 Прочее", style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                },
                confirmButton = {}
            )
        }

        if (showIncomeProjectPicker) {
            AlertDialog(
                onDismissRequest = { showIncomeProjectPicker = false },
                title = { Text("Выберите проект (опционально)") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeProjectId = null
                                    incomeProjectName = "Без проекта"
                                    incomeSubprojectId = null
                                    incomeSubprojectName = ""
                                    showIncomeProjectPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("Без проекта", style = MaterialTheme.typography.bodyMedium) }
                        }
                        items(projects.filter { it.isActive }) { proj ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    incomeProjectId = proj.id
                                    incomeProjectName = proj.name
                                    incomeSubprojectId = null
                                    incomeSubprojectName = ""
                                    showIncomeProjectPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text(proj.name, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                },
                confirmButton = {}
            )
        }

if (showIncomeSubprojectPicker) {
            AlertDialog(
                onDismissRequest = { showIncomeSubprojectPicker = false },
                title = { Text("Выберите подпроект") },
                text = {
                    LazyColumn {
                        item {
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    incomeSubprojectId = null
                                    incomeSubprojectName = ""
                                    showIncomeSubprojectPicker = false
                                }.padding(vertical = 12.dp)
                            ) { Text("Без подпроекта") }
                        }
                        items(
                            projects.firstOrNull { it.id == incomeProjectId }?.subprojects?.filter { it.isActive }.orEmpty()
                        ) { sub ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    incomeSubprojectId = sub.id
                                    incomeSubprojectName = sub.name
                                    showIncomeSubprojectPicker = false
                                }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Folder, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(sub.name)
                            }
                        }
                    }
                },
                confirmButton = {}
            )
        }
    }

}

@Composable
private fun TimesheetActionTile(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    ProlesCard(
        modifier = modifier.height(72.dp),
        shape = RoundedCornerShape(16.dp),
        containerColor = tint.copy(alpha = 0.07f),
        onClick = if (enabled) onClick else null
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProlesIconBadge(icon, tint, size = 32.dp)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    color = ProlesText,
                    maxLines = 2,
                    overflow = TextOverflow.Clip
                )
                Spacer(Modifier.height(1.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = ProlesMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// ═══════════════════════════════════════════════════════
// 🗓 CalendarGrid с красными выходными по умолчанию
// ═══════════════════════════════════════════════════════
@Composable
fun CalendarGrid(
    month: YearMonth,
    selectedDate: LocalDate,
    entries: List<TimeEntry>,
    vacations: List<VacationPeriod>,
    dayOffs: List<DayOff>,
    userId: String,
    onDateSelected: (LocalDate) -> Unit
) {
    val daysInMonth = month.lengthOfMonth()
    val firstDayOffset = (java.time.LocalDate.of(month.year, month.monthValue, 1).dayOfWeek.value - 1) % 7
    val weeksNeeded = ((firstDayOffset + daysInMonth) + 6) / 7
    val cells = mutableListOf<LocalDate?>()
    for (i in 0 until weeksNeeded * 7) {
        if (i < firstDayOffset) {
            cells.add(null)
        } else {
            val day = i - firstDayOffset + 1
            cells.add(if (day <= daysInMonth) LocalDate(month.year, month.monthValue, day) else null)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEachIndexed { index, day ->
                Text(
                    day,
                    Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (index >= 5) ProlesExpense else ProlesMuted
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
        for (week in 0 until weeksNeeded) {
            Row(Modifier.fillMaxWidth().height(48.dp)) {
                for (dayInWeek in 0 until 7) {
                    val date = cells.getOrNull(week * 7 + dayInWeek)
                    if (date == null) {
                        Spacer(Modifier.weight(1f).fillMaxSize().padding(2.dp))
                        continue
                    }

                    val isSelected = date == selectedDate
                    val hasHours = entries.any { it.date == date && it.userId == userId && it.hours > 0f }
                    val hasExpense = entries.any { it.date == date && it.userId == userId && it.hours <= 0f }
                    val isVacation = vacations.any { v -> date >= v.start && date <= v.end }
                    val isUserDayOff = dayOffs.any { it.date == date && it.userId == userId }
                    val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
                    val isDayOff = if (isWeekend) !isUserDayOff else isUserDayOff
                    val isFuture = date > today

                    val background = when {
                        isSelected -> ProlesPrimary
                        isVacation -> ProlesSecondarySoft
                        isDayOff -> ProlesExpenseSoft
                        else -> Color.White
                    }
                    val textColor = when {
                        isSelected -> Color.White
                        isFuture -> ProlesMuted.copy(alpha = 0.55f)
                        isWeekend -> ProlesExpense
                        else -> ProlesText
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .padding(2.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(background)
                            .clickable(enabled = !isFuture) { onDateSelected(date) },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                date.dayOfMonth.toString(),
                                color = textColor,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSelected || isDayOff) FontWeight.SemiBold else FontWeight.Normal
                            )
                            Spacer(Modifier.height(2.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (hasHours) {
                                    Box(Modifier.size(4.dp).background(if (isSelected) Color.White else ProlesPrimary, CircleShape))
                                }
                                if (isVacation) {
                                    Box(Modifier.size(4.dp).background(if (isSelected) Color.White else ProlesSecondary, CircleShape))
                                }
                                if (isDayOff || hasExpense) {
                                    Box(Modifier.size(4.dp).background(if (isSelected) Color.White else ProlesExpense, CircleShape))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ═══════════════════════════════════════════════════════
// 🗓 VacationCalendar (без изменений)
// ═══════════════════════════════════════════════════════
@Composable
fun VacationCalendar(
    month: YearMonth,
    startDate: LocalDate?,
    endDate: LocalDate?,
    existingVacations: List<VacationPeriod>,
    onDateClick: (LocalDate) -> Unit
) {
    val daysInMonth = month.lengthOfMonth()
    val firstDayOfMonth = java.time.LocalDate.of(month.year, month.monthValue, 1)
    val firstDayOffset = (firstDayOfMonth.dayOfWeek.value - 1) % 7
    val totalCells = firstDayOffset + daysInMonth
    val weeksNeeded = (totalCells + 6) / 7 // Адаптивное количество строк
    
    val cells = mutableListOf<LocalDate?>()
    for (i in 0 until weeksNeeded * 7) {
        if (i < firstDayOffset) cells.add(null)
        else {
            val day = i - firstDayOffset + 1
            if (day <= daysInMonth) cells.add(LocalDate(month.year, month.monthValue, day))
            else cells.add(null)
        }
    }

    val existingDays = remember(existingVacations) {
        existingVacations.flatMap { v ->
            (0..v.end.toEpochDays() - v.start.toEpochDays()).map {
                LocalDate.fromEpochDays(v.start.toEpochDays() + it)
            }
        }.toSet()
    }

    val isRangeInsideExisting = remember(startDate, endDate, existingVacations) {
        if (startDate == null || endDate == null) false
        else existingVacations.any { vacation ->
            startDate >= vacation.start && endDate <= vacation.end
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "blink")
    val blinkAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.8f,
        animationSpec = infiniteRepeatable(
            animation = tween(600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "blinkAlpha"
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEach { day ->
                Text(
                    day,
                    Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(4.dp))

        for (week in 0 until weeksNeeded) {
            Row(Modifier.fillMaxWidth().height(40.dp)) {
                for (dayInWeek in 0 until 7) {
                    val cellIndex = week * 7 + dayInWeek
                    val date = cells.getOrNull(cellIndex)

                    val isSelectedStart = date == startDate
                    val isSelectedEnd = date == endDate
                    val inSelectedRange = date != null && startDate != null && endDate != null &&
                            date >= startDate && date <= endDate
                    val isExistingVacation = date != null && date in existingDays
                    val willBeRemoved = inSelectedRange && isExistingVacation && isRangeInsideExisting
                    val willBeAdded = inSelectedRange && !isExistingVacation

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .padding(1.dp)
                            .clickable(enabled = date != null) { date?.let { onDateClick(it) } }
                            .background(
                                when {
                                    willBeRemoved -> Color(0xFFD32F2F).copy(alpha = blinkAlpha)
                                    willBeAdded -> Color(0xFF81C784).copy(alpha = 0.5f)
                                    isSelectedStart || isSelectedEnd -> MaterialTheme.colorScheme.primary
                                    isExistingVacation -> Color(0xFF81D4FA).copy(alpha = 0.4f)
                                    else -> Color.Transparent
                                },
                                MaterialTheme.shapes.small
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        date?.let {
                            Text(
                                text = it.dayOfMonth.toString(),
                                color = when {
                                    willBeRemoved -> Color.White
                                    isSelectedStart || isSelectedEnd -> MaterialTheme.colorScheme.onPrimary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSelectedStart || isSelectedEnd) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
    }
}

// ═══════════════════════════════════════════════════════
// 🏖 VacationPickerDialog (без изменений)
// ═══════════════════════════════════════════════════════
@Composable
fun VacationPickerDialog(
    onDismiss: () -> Unit,
    onConfirm: (LocalDate, LocalDate) -> Unit,
    existingVacations: List<VacationPeriod> = emptyList(),
    existingVacation: VacationPeriod? = null
) {
    var startDate by remember { mutableStateOf(existingVacation?.start) }
    var endDate by remember { mutableStateOf(existingVacation?.end) }
    var currentMonth by remember { mutableStateOf(YearMonth.now()) }

    val isRangeInsideExisting = remember(startDate, endDate, existingVacations) {
        if (startDate == null || endDate == null) false
        else existingVacations.any { vacation ->
            startDate!! >= vacation.start && endDate!! <= vacation.end
        }
    }

    val previewText = remember(startDate, endDate, existingVacations, isRangeInsideExisting) {
        if (startDate == null || endDate == null) {
            "👆 Нажмите на дату начала отпуска"
        } else {
            val selectedDays = (0..endDate!!.toEpochDays() - startDate!!.toEpochDays()).map {
                LocalDate.fromEpochDays(startDate!!.toEpochDays() + it)
            }.toSet()
            val existingDays = existingVacations.flatMap { v ->
                (0..v.end.toEpochDays() - v.start.toEpochDays()).map {
                    LocalDate.fromEpochDays(v.start.toEpochDays() + it)
                }
            }.toSet()

            buildString {
                append("🎉 Выбрано: $startDate — $endDate\n")
                append("(${endDate!!.toEpochDays() - startDate!!.toEpochDays() + 1} дн.)\n")
                if (isRangeInsideExisting) {
                    val daysToRemove = (selectedDays.intersect(existingDays)).size
                    append("🗑️ Режим удаления: $daysToRemove дн. будет удалено")
                } else {
                    val daysToAdd = (selectedDays - existingDays).size
                    append("✅ Режим дополнения: $daysToAdd новых дн. будет добавлено")
                }
            }.trimEnd()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existingVacation != null) "Изменить отпуск" else "Оформить отпуск") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    IconButton(onClick = { currentMonth = currentMonth.minusMonths(1) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад")
                    }
                    Text(
                        "${currentMonth.month.getDisplayName(TextStyle.FULL_STANDALONE, Locale("ru"))} ${currentMonth.year}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    IconButton(onClick = { currentMonth = currentMonth.plusMonths(1) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, "Вперед")
                    }
                }

                VacationCalendar(
                    month = currentMonth,
                    startDate = startDate,
                    endDate = endDate,
                    existingVacations = existingVacations,
                    onDateClick = { date ->
                        when {
                            date == startDate || date == endDate -> {
                                startDate = date
                                endDate = null
                            }
                            startDate == null -> {
                                startDate = date
                                endDate = null
                            }
                            endDate == null -> {
                                if (date < startDate!!) {
                                    endDate = startDate
                                    startDate = date
                                } else {
                                    endDate = date
                                }
                            }
                            else -> {
                                startDate = date
                                endDate = null
                            }
                        }
                    }
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LegendItem(Color(0xFF81D4FA).copy(alpha = 0.4f), "Существующий")
                    LegendItem(Color(0xFF81C784).copy(alpha = 0.5f), "Будет добавлено")
                    if (isRangeInsideExisting) {
                        LegendItem(Color(0xFFD32F2F).copy(alpha = 0.6f), "Будет удалено")
                    }
                }

                Text(
                    text = if (startDate != null && endDate != null) previewText
                    else "👆 Нажмите на дату начала отпуска",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (startDate != null && endDate != null && startDate!! <= endDate!!) {
                        onConfirm(startDate!!, endDate!!)
                    }
                },
                enabled = startDate != null && endDate != null && startDate!! <= endDate!!
            ) { Text("Подтвердить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
        modifier = Modifier.widthIn(max = 400.dp)
    )}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .background(color, MaterialTheme.shapes.small)
        )
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
