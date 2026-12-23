package com.example.prolestimesheet.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.prolestimesheet.network.SalaryComponentDto
import com.example.prolestimesheet.network.SelfPieceComponentRequest
import com.example.prolestimesheet.ui.theme.ProlesCard
import com.example.prolestimesheet.ui.theme.ProlesMuted
import com.example.prolestimesheet.ui.theme.ProlesPrimary
import com.example.prolestimesheet.ui.theme.ProlesPrimaryButton
import com.example.prolestimesheet.ui.theme.ProlesSurface
import com.example.prolestimesheet.ui.theme.ProlesText
import com.example.prolestimesheet.ui.viewmodel.TimesheetViewModel
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MySalaryScreen(
    viewModel: TimesheetViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val projects by viewModel.projects.collectAsState()
    val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
    val year = today.year
    val month = today.monthNumber
    val monthNames = listOf(
        "января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря"
    )
    val monthLabel = monthNames[month - 1]

    var components by remember { mutableStateOf<List<SalaryComponentDto>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }

    var showAddDialog by remember { mutableStateOf(false) }
    var description by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    var selectedProjectId by remember { mutableStateOf<String?>(null) }
    var selectedSubprojectId by remember { mutableStateOf<String?>(null) }
    var projectMenuExpanded by remember { mutableStateOf(false) }
    var subprojectMenuExpanded by remember { mutableStateOf(false) }

    val selectedProject = projects.firstOrNull { it.id == selectedProjectId }
    val activeSubprojects = selectedProject?.subprojects?.filter { it.isActive }.orEmpty()
    val scope = rememberCoroutineScope()

    suspend fun reloadComponents() {
        isLoading = true
        viewModel.fetchMyPieceComponents(year, month)
            .onSuccess {
                components = it
                errorMessage = ""
            }
            .onFailure {
                errorMessage = it.message ?: "Не удалось загрузить ваши сдельные работы"
            }
        isLoading = false
    }

    LaunchedEffect(year, month) {
        reloadComponents()
    }

    fun clearForm() {
        description = ""
        amountText = ""
        selectedProjectId = null
        selectedSubprojectId = null
        projectMenuExpanded = false
        subprojectMenuExpanded = false
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Моя зарплата") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                }
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ProlesCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.AccountBalanceWallet,
                        contentDescription = null,
                        tint = ProlesPrimary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Сдельные работы",
                            style = MaterialTheme.typography.titleMedium,
                            color = ProlesText
                        )
                        Text(
                            "За $monthLabel $year",
                            style = MaterialTheme.typography.bodySmall,
                            color = ProlesMuted
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Здесь отображаются только компоненты, которые вы добавили самостоятельно. Назначенные руководителем ставки и условия остаются скрыты.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ProlesMuted
                )
            }

            if (errorMessage.isNotBlank()) {
                Text(
                    errorMessage,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            when {
                isLoading -> {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                components.isEmpty() -> {
                    ProlesCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Пока нет добавленных сдельных работ",
                            style = MaterialTheme.typography.titleSmall,
                            color = ProlesText
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Добавьте выполненную работу и укажите сумму. Руководитель увидит её при расчёте зарплаты.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ProlesMuted
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(components, key = { it.id }) { component ->
                            val projectName = projects
                                .firstOrNull { it.id == component.projectId }
                                ?.name
                                ?: "Без проекта"
                            ProlesCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            component.description,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = ProlesText
                                        )
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            projectName,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = ProlesMuted
                                        )
                                        if (component.subprojectName.isNotBlank()) {
                                            Text(
                                                component.subprojectName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = ProlesMuted
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        String.format("%.2f ₽", component.amount),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = ProlesPrimary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ProlesPrimaryButton(
                text = "Добавить сдельную работу",
                onClick = {
                    clearForm()
                    showAddDialog = true
                },
                icon = Icons.Default.Add
            )
        }
    }

    if (showAddDialog) {
        val parsedAmount = amountText.replace(',', '.').toDoubleOrNull()
        AlertDialog(
            onDismissRequest = {
                if (!isSaving) showAddDialog = false
            },
            title = { Text("Новая сдельная работа") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it.take(500) },
                        label = { Text("Что выполнено") },
                        placeholder = { Text("Например, изготовление и монтаж узла") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        enabled = !isSaving
                    )
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = {
                            if (it.isEmpty() || it.all { c -> c.isDigit() || c == '.' || c == ',' }) {
                                amountText = it
                            }
                        },
                        label = { Text("Сумма, ₽") },
                        placeholder = { Text("Например, 2500") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !isSaving
                    )

                    Box(Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { projectMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !isSaving,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(selectedProject?.name ?: "Без проекта")
                        }
                        DropdownMenu(
                            expanded = projectMenuExpanded,
                            onDismissRequest = { projectMenuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Без проекта") },
                                onClick = {
                                    selectedProjectId = null
                                    selectedSubprojectId = null
                                    projectMenuExpanded = false
                                }
                            )
                            projects.filter { it.isActive }.forEach { project ->
                                DropdownMenuItem(
                                    text = { Text(project.name) },
                                    onClick = {
                                        selectedProjectId = project.id
                                        selectedSubprojectId = null
                                        projectMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    if (activeSubprojects.isNotEmpty()) {
                        Box(Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { subprojectMenuExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isSaving,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    activeSubprojects.firstOrNull { it.id == selectedSubprojectId }?.name
                                        ?: "Без подпроекта"
                                )
                            }
                            DropdownMenu(
                                expanded = subprojectMenuExpanded,
                                onDismissRequest = { subprojectMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Без подпроекта") },
                                    onClick = {
                                        selectedSubprojectId = null
                                        subprojectMenuExpanded = false
                                    }
                                )
                                activeSubprojects.forEach { subproject ->
                                    DropdownMenuItem(
                                        text = { Text(subproject.name) },
                                        onClick = {
                                            selectedSubprojectId = subproject.id
                                            subprojectMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (errorMessage.isNotBlank()) {
                        Text(
                            errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text(
                        "Компонент будет добавлен в расчёт за текущий месяц. Руководитель сможет изменить или убрать его при расчёте зарплаты.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ProlesMuted
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val value = parsedAmount ?: 0.0
                        if (!isSaving && description.isNotBlank() && value.isFinite() && value > 0.0) {
                            scope.launch {
                                isSaving = true
                                errorMessage = ""
                                val result = viewModel.createMyPieceComponent(
                                    SelfPieceComponentRequest(
                                        description = description.trim(),
                                        amount = value,
                                        projectId = selectedProjectId,
                                        subprojectId = selectedSubprojectId
                                    )
                                )
                                result.onSuccess {
                                    showAddDialog = false
                                    clearForm()
                                    reloadComponents()
                                }.onFailure {
                                    errorMessage = it.message ?: "Не удалось добавить сдельную работу"
                                }
                                isSaving = false
                            }
                        }
                    },
                    enabled = !isSaving && description.isNotBlank() &&
                        parsedAmount != null && parsedAmount.isFinite() && parsedAmount > 0.0
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Добавить")
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { if (!isSaving) showAddDialog = false },
                    enabled = !isSaving
                ) { Text("Отмена") }
            },
            shape = RoundedCornerShape(24.dp),
            containerColor = ProlesSurface,
            titleContentColor = ProlesText,
            textContentColor = ProlesText
        )
    }
}
