@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.deepcook.app.feature.cooking

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.deepcook.app.R
import com.deepcook.app.core.designsystem.*
import com.deepcook.app.core.model.Recipe
import com.deepcook.app.core.model.UserPreferences
import com.deepcook.app.data.CookTimerService
import com.deepcook.app.data.ai.AiExchange
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val TimerPresets = listOf(1, 3, 5, 10, 15, 30)

/**
 * The cooking view: one step at a time in large type, a timer, and (in later stages) the
 * assistant bar. It renders the same [Recipe.steps] as the step reader, so both stay in sync.
 */
@Composable
fun CookingScreen(
    recipe: Recipe,
    vm: CookingViewModel,
    preferences: UserPreferences,
    onBack: () -> Unit,
    onComplete: () -> Unit,
    onDeleteNote: (String) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showTimers by remember { mutableStateOf(false) }
    var showDirectory by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var showNotes by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    // A small orb expands with live words and keeps the recipe controls available underneath.
    var assistant by remember { mutableStateOf(AssistantPhase.Hidden) }
    var transcript by remember { mutableStateOf("") }
    var awaitingVoiceAnswer by remember { mutableStateOf(false) }
    var listeningJob by remember { mutableStateOf<Job?>(null) }
    var bottomBarHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val questionFocus = remember { FocusRequester() }
    var level by remember { mutableFloatStateOf(0f) }
    var assistantError by remember { mutableStateOf<String?>(null) }
    var announcedNote by remember(recipe.id) { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val speaker = remember(preferences.ttsVoice) { TtsSpeaker(context, preferences.ttsVoice) }
    // On-device recognition: the platform service on this phone accepts the request and never
    // calls back, and the system dialog fails the same way, so the bundled sherpa-onnx model is
    // the primary path. No service, no network.
    val offline = remember { OfflineSpeechInput(context) }
    // Prepare the offline recognizers while the first step is visible.
    LaunchedEffect(offline) { offline.prepare() }
    val wakeRef = remember { mutableStateOf<WakeWordEngine?>(null) }
    val wakeEvents = remember { Channel<Unit>(Channel.CONFLATED) }
    val voiceEvents = remember { Channel<Unit>(Channel.CONFLATED) }
    val index = state.stepIndex.coerceIn(recipe.steps.indices)
    val step = recipe.steps[index]
    val lastStep = index == recipe.steps.lastIndex

    LaunchedEffect(vm, preferences.speakAnswers) {
        if (!preferences.speakAnswers) return@LaunchedEffect
        vm.speech.collect { sentence -> speaker.speak(sentence) }
    }
    DisposableEffect(speaker) {
        onDispose { speaker.destroy() }
    }
    DisposableEffect(offline) {
        onDispose { offline.release() }
    }
    LaunchedEffect(state.notes, preferences.speakAnswers) {
        val latest = state.notes.firstOrNull() ?: return@LaunchedEffect
        if (!preferences.speakAnswers) return@LaunchedEffect
        if (!announcedNote) {
            announcedNote = true
            speaker.speak("上次你说：${latest.text}")
        }
    }

    LaunchedEffect(state.ready) {
        if (state.ready) CookTimerService.start(context)
    }
    KeepAwake(preferences.keepScreenOn)

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Used only when the in-app recognizer fails: the system speech dialog is slower but works
    // on phones whose speech service misbehaves inside a third-party app.
    val systemVoice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = if (result.resultCode == Activity.RESULT_OK) {
            result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .orEmpty()
                .trim()
        } else {
            ""
        }
        if (spoken.isNotEmpty()) {
            speaker.stop()
            vm.ask(spoken)
        } else {
            // Previously a cancelled or empty dialog returned silently, which looked like
            // "the microphone did nothing" even though the dialog had opened.
            scope.launch { snackbars.showSnackbar("没听到内容，可以再说一次，或者直接打字") }
        }
    }

    fun launchSystemVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说一句，然后点发送")
        }
        runCatching { systemVoice.launch(intent) }
            .onFailure { scope.launch { snackbars.showSnackbar("系统语音也打不开，先用键盘吧") } }
    }

    fun beginListening(fromWake: Boolean = false) {
        listeningJob?.cancel()
        offline.stop()
        wakeRef.value?.stop()
        speaker.stop()
        listening = true
        assistantError = null
        transcript = ""
        awaitingVoiceAnswer = false
        level = 0f
        assistant = if (fromWake) AssistantPhase.Greeting else AssistantPhase.Listening
        // Give the audio route a moment after TTS stops, otherwise the first syllable is clipped.
        listeningJob = scope.launch {
            delay(if (preferences.wakeWordEnabled) 500 else 250)
            if (!listening) return@launch
            offline.start(
                onLevel = { value ->
                    level = value
                    if (value > 0.05f && assistant == AssistantPhase.Greeting) {
                        assistant = AssistantPhase.Listening
                    }
                },
                onPartial = { text ->
                    transcript = text
                    if (text.isNotBlank()) assistant = AssistantPhase.Listening
                },
                onProcessing = { assistant = AssistantPhase.Recognizing },
                onFinal = { recognized ->
                    listening = false
                    transcript = recognized
                    awaitingVoiceAnswer = true
                    assistant = AssistantPhase.Recognizing
                    keyboard?.hide()
                    speaker.stop()
                    vm.ask(recognized)
                    voiceEvents.trySend(Unit)
                },
                onError = { message ->
                    listening = false
                    voiceEvents.trySend(Unit)
                    assistantError = message
                    assistant = AssistantPhase.Failed
                },
            )
        }
    }

    fun closeAssistant() {
        listeningJob?.cancel()
        offline.stop()
        listening = false
        awaitingVoiceAnswer = false
        assistant = AssistantPhase.Hidden
        if (preferences.wakeWordEnabled) wakeRef.value?.start()
    }

    BackHandler {
        if (assistant == AssistantPhase.Hidden) onBack() else closeAssistant()
    }

    // Recognition's second pass must finish before any earlier AI answer can be displayed.
    LaunchedEffect(state.ai.answer, state.ai.thinking, assistant, awaitingVoiceAnswer) {
        if (assistant == AssistantPhase.Recognizing && awaitingVoiceAnswer && (state.ai.answer.isNotEmpty() || state.ai.thinking)) {
            assistant = AssistantPhase.Answering
        }
    }
    // Fold the sheet away once the answer has been shown and read out.
    LaunchedEffect(assistant, state.ai.answer, state.ai.thinking) {
        if (assistant == AssistantPhase.Answering && !state.ai.thinking && state.ai.answer.isNotEmpty()) {
            delay(if (preferences.speakAnswers) 4_000 else 2_500)
            if (assistant == AssistantPhase.Answering) assistant = AssistantPhase.Hidden
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            beginListening()
        } else {
            scope.launch { snackbars.showSnackbar("没有麦克风权限，先打字吧。") }
        }
    }

    fun requestMic() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            beginListening()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val wakeWord = remember { WakeWordEngine(context) { wakeEvents.trySend(Unit) } }
    SideEffect { wakeRef.value = wakeWord }
    val lifecycleOwner = LocalLifecycleOwner.current
    val wakeEnabled = rememberUpdatedState(preferences.wakeWordEnabled)

    // Wake-word activation opens the same orb as the microphone button.
    LaunchedEffect(wakeEvents) {
        for (ignored in wakeEvents) {
            if (wakeEnabled.value && !listening &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                buzz(context)
                beginListening(fromWake = true)
            }
        }
    }
    // After a spoken question, give the answer a moment, then listen for the wake word again.
    LaunchedEffect(voiceEvents) {
        for (ignored in voiceEvents) {
            delay(2_500)
            if (wakeEnabled.value && !listening &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) wakeWord.start()
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (wakeEnabled.value && !listening && hasMicrophone(context)) wakeWord.start()
                Lifecycle.Event.ON_PAUSE -> {
                    wakeWord.stop()
                    // Leaving the screen must also close the microphone: this app never records
                    // while it is in the background, which is why no microphone foreground
                    // service is declared.
                    if (listening) {
                        listeningJob?.cancel()
                        offline.stop()
                        listening = false
                        awaitingVoiceAnswer = false
                        assistant = AssistantPhase.Hidden
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            wakeWord.release()
        }
    }
    LaunchedEffect(preferences.wakeWordEnabled) {
        if (!preferences.wakeWordEnabled) {
            wakeWord.stop()
            return@LaunchedEffect
        }
        if (!hasMicrophone(context)) {
            snackbars.showSnackbar("开启唤醒词需要麦克风权限")
            return@LaunchedEffect
        }
        if (!listening && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            wakeWord.start()
        }
    }

    // The assistant floats above the measured controls, with no modal backdrop or touch shield.
    Box(Modifier.fillMaxSize()) {
        Scaffold(
        // The whole screen ends above the keyboard, so the input row sits exactly on top of it
        // instead of being covered or padded twice.
        modifier = Modifier.windowInsetsPadding(
            WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
        ),
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        recipe.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                navigationIcon = { BackButton(onBack) },
                actions = {
                    IconButton(onClick = { showDirectory = true }, enabled = state.ready) {
                        Icon(Icons.Rounded.FormatListNumbered, stringResource(R.string.step_directory))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
        bottomBar = {
            Surface(modifier = Modifier.onSizeChanged { bottomBarHeight = it.height }, tonalElevation = 3.dp) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        Modifier.widthIn(max = 720.dp).fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.timers.isNotEmpty()) {
                            TimerRow(
                                timers = state.timers,
                                onCancel = vm::cancelTimer,
                            )
                        }
                        if (state.ai.question.isNotEmpty()) {
                            AiAnswerCard(state.ai, onClick = { showHistory = true })
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = question,
                                onValueChange = {
                                    if (listening) closeAssistant()
                                    question = it.take(120)
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp).focusRequester(questionFocus),
                                placeholder = { Text("问一句：盐放多少？") },
                                singleLine = true,
                                shape = RoundedCornerShape(24.dp),
                                textStyle = MaterialTheme.typography.bodyMedium,
                            )
                            if (preferences.voiceInputEnabled) {
                                // A stop square while listening reads as "正在收声，点这里停";
                                // the microphone icon alone looked like a mute toggle.
                                val mic: @Composable () -> Unit = {
                                    Icon(
                                        if (listening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                                        if (listening) "停止听" else "说话",
                                    )
                                }
                                if (listening) {
                                    FilledIconButton(
                                        onClick = { closeAssistant() },
                                        modifier = Modifier.size(52.dp),
                                    ) { mic() }
                                } else {
                                    FilledTonalIconButton(
                                        onClick = { requestMic() },
                                        modifier = Modifier.size(52.dp),
                                    ) { mic() }
                                }
                            }
                            FilledIconButton(
                                onClick = {
                                    if (listening) closeAssistant()
                                    speaker.stop()
                                    vm.ask(question)
                                    question = ""
                                    keyboard?.hide()
                                },
                                enabled = state.ready && question.isNotBlank(),
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Send, "发送")
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = { vm.goTo(index - 1) },
                                enabled = state.ready && index > 0,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("上一步")
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    askForNotifications()
                                    showTimers = true
                                },
                                enabled = state.ready,
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.Rounded.Timer, "计时")
                            }
                            Button(
                                onClick = {
                                    if (lastStep) vm.complete(onComplete) else vm.goTo(index + 1)
                                },
                                enabled = state.ready,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                            ) {
                                Text(if (lastStep) "完成" else "下一步")
                                Spacer(Modifier.width(6.dp))
                                Icon(
                                    if (lastStep) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.ArrowForward,
                                    null,
                                    Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
                if (state.notes.isNotEmpty()) {
                    NoteBanner(note = state.notes.first(), count = state.notes.size, onClick = { showNotes = true })
                }
                Column(
                    Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "第 ${index + 1} / ${recipe.steps.size} 步",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    LinearProgressIndicator(
                        progress = { (index + 1f) / recipe.steps.size },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                key(step.id) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Text(step.title, style = MaterialTheme.typography.headlineMedium)
                                StepTiming(step)
                                if (preferences.showStepImages && step.image != null) {
                                    RecipeImage(
                                        step.image,
                                        Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(16.dp)),
                                    )
                                }
                                Text(
                                    step.text,
                                    fontSize = preferences.readingSize.readerSp.sp,
                                    lineHeight = (preferences.readingSize.readerSp * 1.5).sp,
                                )
                            }
                        }
                        val ingredients = recipe.ingredients.filter { it.id in step.ingredientRefs }
                        if (ingredients.isNotEmpty() || step.visibleCue != null) {
                            Column(
                                Modifier.padding(horizontal = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (ingredients.isNotEmpty()) {
                                    Text(
                                        "本步材料",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        ingredients.joinToString("、") { "${it.name} ${it.amount}" },
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                step.visibleCue?.let { CueNote(it) }
                            }
                        }
                    }
                }
            }
        }
    }
        AssistantPanel(
            phase = assistant,
            level = level,
            transcript = transcript,
            question = state.ai.question,
            answer = state.ai.answer,
            thinking = state.ai.thinking,
            error = assistantError,
            onCancel = { closeAssistant() },
            onRetry = { beginListening() },
            onType = {
                closeAssistant()
                questionFocus.requestFocus()
                keyboard?.show()
            },
            onAnswer = {
                closeAssistant()
                showHistory = true
            },
            modifier = Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .padding(bottom = with(density) { bottomBarHeight.toDp() } + 12.dp),
        )
    }

    if (showTimers) {
        ModalBottomSheet(onDismissRequest = { showTimers = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("加一个计时", style = MaterialTheme.typography.titleLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TimerPresets.forEach { minutes ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                vm.addTimer(minutes)
                                showTimers = false
                            },
                            label = { Text("$minutes 分钟") },
                        )
                    }
                }
                Text(
                    "到点会响铃并弹出通知，切到后台也会提醒。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showDirectory) {
        ModalBottomSheet(onDismissRequest = { showDirectory = false }) {
            LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
                item { Text("步骤目录", Modifier.padding(24.dp), style = MaterialTheme.typography.titleLarge) }
                items(recipe.steps.size) { n ->
                    ListItem(
                        headlineContent = { Text(recipe.steps[n].title) },
                        leadingContent = { StepNumber(n + 1) },
                        trailingContent = { if (n == index) Icon(Icons.Rounded.Check, "当前步骤") },
                        modifier = Modifier.fillMaxWidth().background(
                            if (n == index) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                        ).clickable {
                            vm.goTo(n)
                            showDirectory = false
                        },
                    )
                }
            }
        }
    }

    if (showHistory) {
        val exchanges = buildList {
            addAll(state.ai.history)
            if (state.ai.question.isNotEmpty() && lastOrNull()?.question != state.ai.question) {
                add(AiExchange(state.ai.question, state.ai.answer))
            }
        }
        ModalBottomSheet(onDismissRequest = { showHistory = false }) {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item { Text("这次做菜的问与答", style = MaterialTheme.typography.titleLarge) }
                if (exchanges.isEmpty()) {
                    item {
                        Text(
                            "还没有问过 AI。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 32.dp),
                        )
                    }
                }
                items(exchanges.size) { position ->
                    val exchange = exchanges[position]
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            exchange.question,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(exchange.answer, style = MaterialTheme.typography.bodyLarge)
                    }
                    if (position == exchanges.lastIndex) Spacer(Modifier.height(32.dp))
                }
            }
        }
    }

    if (showNotes) {
        ModalBottomSheet(onDismissRequest = { showNotes = false }) {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item { Text("这道菜的备注", style = MaterialTheme.typography.titleLarge) }
                items(state.notes.size) { position ->
                    val note = state.notes[position]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(note.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        IconButton(onClick = { onDeleteNote(note.id) }) {
                            Icon(Icons.Rounded.Delete, "删除备注")
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun NoteBanner(note: com.deepcook.app.core.model.DishNote, count: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Row(
            Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.EditNote,
                null,
                Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    "上次：${note.text}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (count > 1) {
                    Text(
                        "还有 ${count - 1} 条",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = .72f),
                    )
                }
            }
            Icon(
                Icons.Rounded.ChevronRight,
                null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

@Composable
private fun AiAnswerCard(ai: CookingViewModel.AiUi, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                ai.question,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = .75f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (ai.answer.isNotEmpty()) ai.answer else if (ai.thinking) "正在想…" else "",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TimerRow(timers: List<com.deepcook.app.core.model.CookTimer>, onCancel: (String) -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timers) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        timers.forEach { timer ->
            AssistChip(
                onClick = { onCancel(timer.id) },
                label = { Text("${timer.label} · ${remainingLabel(timer.endsAt, now)}") },
                trailingIcon = { Icon(Icons.Rounded.Close, "取消计时", Modifier.size(16.dp)) },
            )
        }
    }
}

private fun remainingLabel(endsAt: Long, now: Long): String {
    val seconds = ((endsAt - now).coerceAtLeast(0) + 999) / 1_000
    return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
}

@Composable
private fun CueNote(text: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Rounded.Visibility,
            null,
            Modifier.padding(top = 2.dp).size(18.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("观察提示", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun hasMicrophone(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

/** A short buzz when the wake word fires, so the user knows the phone is listening. */
private fun buzz(context: Context) {
    runCatching {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        vibrator?.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
