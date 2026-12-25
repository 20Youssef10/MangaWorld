package com.exapps.mangaworld.presentation.goals
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.core.data.*
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GoalsScreen(
    onBack: () -> Unit,
    viewModel: GoalsViewModel = hiltViewModel()
) {
    val goals by viewModel.goals.collectAsStateWithLifecycle()
    val achievements by viewModel.achievements.collectAsStateWithLifecycle()
    val totalPages by viewModel.totalPagesRead.collectAsStateWithLifecycle()
    val totalChapters by viewModel.totalChaptersRead.collectAsStateWithLifecycle()
    var showCreateDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.goals_and_achievements), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            // Stats overview
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatCard(
                        modifier = Modifier.weight(1f),
                        title = stringResource(R.string.total_pages),
                        value = "$totalPages",
                        emoji = "📖"
                    )
                    StatCard(
                        modifier = Modifier.weight(1f),
                        title = stringResource(R.string.total_chapters),
                        value = "$totalChapters",
                        emoji = "📚"
                    )
                }
            }

            // Goals section
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.active_goals),
                        style = MaterialTheme.typography.titleMedium,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = { showCreateDialog = true }) {
                        Icon(Icons.Filled.Add, stringResource(R.string.add_goal), tint = MangaColors.Cyan)
                    }
                }
            }

            if (goals.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
                        shape = RoundedCornerShape(MangaCorner.xxxl)
                    ) {
                        Text(
                            stringResource(R.string.str_357),
                            modifier = Modifier.padding(Spacing.xl),
                            color = MangaColors.OnSurfaceVariant
                        )
                    }
                }
            } else {
                items(goals) { goal ->
                    GoalCard(
                        goal = goal,
                        onDelete = { viewModel.deleteGoal(goal.id) }
                    )
                }
            }

            // Achievements section
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.more_goals),
                    style = MaterialTheme.typography.titleMedium,
                    color = MangaColors.OnSurface,
                    fontWeight = FontWeight.Bold
                )
            }

            items(achievements) { achievement ->
                AchievementCard(achievement)
            }
        }
    }

    if (showCreateDialog) {
        CreateGoalDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { type, target, period ->
                viewModel.createGoal(type, target, period)
                showCreateDialog = false
            }
        )
    }
}

@Composable
private fun StatCard(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    emoji: String
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
        shape = RoundedCornerShape(MangaCorner.xxxl)
    ) {
        Column(
            modifier = Modifier.padding(Spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(emoji, fontSize = 24.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                title,
                style = MaterialTheme.typography.bodySmall,
                color = MangaColors.OnSurfaceVariant
            )
            Text(
                value,
                style = MaterialTheme.typography.headlineSmall,
                color = MangaColors.OnSurface,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun GoalCard(
    goal: ReadingGoal,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
        shape = RoundedCornerShape(MangaCorner.xxxl)
    ) {
        Column(
            modifier = Modifier.padding(Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        stringResource(goal.type.labelRes),
                        style = MaterialTheme.typography.titleMedium,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        stringResource(R.string.fmt_064, goal.targetValue, stringResource(goal.period.labelRes)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MangaColors.OnSurfaceVariant
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, stringResource(R.string.delete), tint = MangaColors.Error)
                }
            }

            LinearProgressIndicator(
                progress = { goal.progressPercent },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(MangaCorner.xs)),
                color = if (goal.isCompleted) MangaColors.Cyan else MangaColors.Primary,
                trackColor = MangaColors.Muted.copy(alpha = 0.3f)
            )

            Text(
                stringResource(
                    R.string.goal_progress_format,
                    goal.currentValue, goal.targetValue, (goal.progressPercent * 100).toInt()
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MangaColors.OnSurfaceVariant
            )
        }
    }
}

@Composable
private fun AchievementCard(achievementUi: com.exapps.mangaworld.core.firebase.AchievementUi) {
    val achievement = achievementUi.definition
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (achievementUi.isUnlocked) MangaColors.Surface else MangaColors.Surface.copy(alpha = 0.5f)
        ),
        shape = RoundedCornerShape(MangaCorner.xxxl)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.xl),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (achievementUi.isUnlocked) MangaColors.Cyan.copy(alpha = 0.2f)
                        else MangaColors.Muted.copy(alpha = 0.2f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    achievement.icon,
                    fontSize = 24.sp,
                    color = if (achievementUi.isUnlocked) MangaColors.OnSurface else MangaColors.Muted
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    achievement.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (achievementUi.isUnlocked) MangaColors.OnSurface else MangaColors.Muted,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    achievement.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.OnSurfaceVariant
                )
            }
            if (achievementUi.isUnlocked) {
                Text("✓", color = MangaColors.Cyan, fontWeight = FontWeight.Bold)
            }
        }
    }
}

// Chip colours mirror GenreChip's tokens (Components.kt): solid Primary
// container with white label when selected, MutedLight label unselected.
@Composable
private fun goalChipColors(): FilterChipColors = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MangaColors.Primary,
    selectedLabelColor = Color.White,
    containerColor = MangaColors.SurfaceHigh,
    labelColor = MangaColors.MutedLight
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateGoalDialog(
    onDismiss: () -> Unit,
    onCreate: (GoalType, Int, GoalPeriod) -> Unit
) {
    var selectedType by remember { mutableStateOf(GoalType.PAGES_READ) }
    var targetValue by remember { mutableStateOf("10") }
    var selectedPeriod by remember { mutableStateOf(GoalPeriod.DAILY) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.create_new_goal)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.str_430), color = MangaColors.OnSurface)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GoalType.entries.forEach { type ->
                        FilterChip(
                            modifier = Modifier.minimumInteractiveComponentSize(),
                            selected = selectedType == type,
                            onClick = { selectedType = type },
                            label = { Text(stringResource(type.labelRes)) },
                            colors = goalChipColors()
                        )
                    }
                }

                OutlinedTextField(
                    value = targetValue,
                    onValueChange = { targetValue = it.filter { c -> c.isDigit() } },
                    label = { Text(stringResource(R.string.target_value)) },
                    suffix = { Text(stringResource(selectedType.unitRes)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(stringResource(R.string.str_168), color = MangaColors.OnSurface)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GoalPeriod.entries.forEach { period ->
                        FilterChip(
                            modifier = Modifier.minimumInteractiveComponentSize(),
                            selected = selectedPeriod == period,
                            onClick = { selectedPeriod = period },
                            label = { Text(stringResource(period.labelRes)) },
                            colors = goalChipColors()
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    targetValue.toIntOrNull()?.let { target ->
                        onCreate(selectedType, target, selectedPeriod)
                    }
                },
                enabled = targetValue.toIntOrNull() != null && (targetValue.toIntOrNull() ?: 0) > 0
            ) {
                Text(stringResource(R.string.create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
