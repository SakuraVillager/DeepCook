@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.deepcook.app.feature.recipe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.deepcook.app.core.designsystem.KitchenAssistantOrb
import com.deepcook.app.core.model.Ingredient
import com.deepcook.app.core.model.Recipe
import com.deepcook.app.core.model.RecipeStep
import com.deepcook.app.data.ai.ServingScale

@Composable
fun RecipeAssistant(
    recipe: Recipe,
    state: DishAiViewModel.UiState,
    amountOf: (Ingredient) -> String,
    onSubstitute: (Ingredient) -> Unit,
    onDiagnose: (String) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    step: RecipeStep? = null,
) {
    var open by rememberSaveable(recipe.id) { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var draft by rememberSaveable(recipe.id) { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    fun close() {
        picking = false
        open = false
    }
    fun send() {
        val text = draft.trim()
        if (text.isEmpty()) return
        draft = ""
        keyboard?.hide()
        onDiagnose(text)
    }
    KitchenAssistantOrb(onClick = { open = true }, modifier = modifier)
    if (!open) return
    ModalBottomSheet(onDismissRequest = { close() }) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (picking) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { picking = false }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回小厨")
                        }
                        Text("没有哪样材料？", style = MaterialTheme.typography.titleLarge)
                    }
                }
                items(recipe.ingredients.size) { index ->
                    val ingredient = recipe.ingredients[index]
                    ListItem(
                        headlineContent = { Text(ingredient.name) },
                        supportingContent = { Text(amountOf(ingredient)) },
                        modifier = Modifier.fillMaxWidth().clickable {
                            picking = false
                            onSubstitute(ingredient)
                        },
                    )
                }
            } else {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("小厨", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (state.answer != null) TextButton(onClick = onDismiss) { Text("清除回答") }
                        IconButton(onClick = { close() }) { Icon(Icons.Rounded.Close, "关闭小厨") }
                    }
                    Text(
                        step?.let { "第 ${it.order} 步 · ${it.title}" } ?: recipe.title,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (recipe.ingredients.isNotEmpty()) {
                    item {
                        AssistChip(
                            onClick = { keyboard?.hide(); picking = true },
                            label = { Text("缺料替代") },
                            leadingIcon = { Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(18.dp)) },
                        )
                    }
                }
                item {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (step == null) "想问小厨什么？" else "想问这一步什么？") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        trailingIcon = {
                            IconButton(onClick = { send() }, enabled = draft.isNotBlank()) {
                                Icon(Icons.AutoMirrored.Rounded.Send, "发送")
                            }
                        },
                    )
                }
                state.answer?.let { answer -> item { AnswerCard(answer, onRetry) } }
            }
        }
    }
}

/** The serving picker that sits in the 材料 section header; null restores the printed amounts. */
@Composable
fun ServingsPicker(state: DishAiViewModel.UiState, onSelect: (Int?, Double?) -> Unit) {
    val base = state.servingsBase
    var custom by remember { mutableStateOf(false) }
    var customBase by remember(state.servingsBase) { mutableStateOf(state.servingsBase?.toString().orEmpty()) }
    var customTarget by remember(state.targetServings) { mutableStateOf(state.targetServings?.toString().orEmpty()) }
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(
                state.targetServings?.let { "$it 人份" } ?: state.servingsLabel.takeIf { base != null }.orEmpty().ifBlank { "人数换算" },
                style = MaterialTheme.typography.labelLarge,
            )
            Icon(Icons.Rounded.ArrowDropDown, "换算份量")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("原始份量（${state.servingsLabel}）") },
                onClick = {
                    expanded = false
                    onSelect(null, null)
                },
            )
            (base?.let(ServingScale::options) ?: emptyList()).forEach { count ->
                DropdownMenuItem(
                    text = { Text("$count 人份") },
                    onClick = {
                        expanded = false
                        onSelect(count, null)
                    },
                )
            }
            DropdownMenuItem(text = { Text("自定义人数…") }, onClick = { expanded = false; custom = true })
        }
    }
    if (custom) {
        val baseNumber = customBase.toDoubleOrNull()
        val targetNumber = customTarget.toIntOrNull()
        AlertDialog(
            onDismissRequest = { custom = false },
            title = { Text("按用餐人数换算") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("先确认原配方对应几人份，再填写用餐人数。范围份量按较小值预填，可自行调整。")
                OutlinedTextField(value = customBase, onValueChange = { customBase = it }, label = { Text("原配方人数") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
                OutlinedTextField(value = customTarget, onValueChange = { customTarget = it }, label = { Text("自定义人数（1–100）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            } },
            confirmButton = { TextButton(enabled = baseNumber != null && baseNumber in 0.5..100.0 && targetNumber != null && targetNumber in 1..100,
                onClick = { onSelect(targetNumber, baseNumber); custom = false }) { Text("换算") } },
            dismissButton = { TextButton(onClick = { custom = false }) { Text("取消") } },
        )
    }

}

@Composable
private fun AnswerCard(answer: DishAiViewModel.Answer, onRetry: () -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                answer.asked,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = .75f),
            )
            Text(
                if (answer.text.isNotEmpty()) answer.text else if (answer.thinking) "正在想…" else "",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (answer.thinking) LinearProgressIndicator(Modifier.fillMaxWidth())
            answer.hint?.let { hint ->
                Text(
                    hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = .75f),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (answer.source) {
                        DishAiViewModel.Source.AI -> "AI 建议，仅供参考"
                        DishAiViewModel.Source.LOCAL -> "本地经验，可直接用"
                        DishAiViewModel.Source.FALLBACK -> "来自菜谱原文"
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = .7f),
                )
                // A local answer is the whole answer; anything else can be asked again.
                if (!answer.thinking && answer.source != DishAiViewModel.Source.LOCAL) {
                    TextButton(onClick = onRetry) {
                        Text(if (answer.source == DishAiViewModel.Source.AI) "再问一次" else "再试一次")
                    }
                }
            }
        }
    }
}
