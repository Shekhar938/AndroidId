Technical Specification & Implementation Prompt: Gemini Agentic Mobile IDE
Goal & Architecture Overview
Build a standalone, open-source Android IDE application in Kotlin and Jetpack Compose that embeds an autonomous software engineering agent powered by Gemini 2.5 Pro / Flash.
The app includes:
 * An encrypted on-device keystore for the user's Gemini API key.
 * A full-featured code editor view using sora-editor.
 * An on-device execution/compiler sandbox (Eclipse ECJ + D8) for building Java/Android apps locally.
 * An autonomous ReAct (Reason + Act) agent loop utilizing native Gemini Function Calling to inspect, edit, multi-patch files, and run local compiler diagnostics iteratively.
1. Project Configuration & Dependencies
In app/build.gradle.kts:
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.agentide.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.agentide.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Jetpack Compose BOM & UI
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Hardware Security & Storage
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Official Google GenAI SDK
    implementation("com.google.ai.client.generativeai:generativeai:0.9.0")

    // Sora Editor Core (Code view)
    implementation(platform("io.github.Rosemoe.sora-editor:bom:0.23.4"))
    implementation("io.github.Rosemoe.sora-editor:editor")
    implementation("io.github.Rosemoe.sora-editor:language-java")

    // Coroutines & JSON
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.json:json:20240303")
}

2. Secure Config Layer (EncryptedConfigManager.kt)
Store the Gemini API token using AES-256 GCM backed by the Android KeyStore.
package com.agentide.app.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class EncryptedConfigManager(context: Context) {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "agent_secure_vault.enc",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun saveApiKey(key: String) = prefs.edit().putString("gemini_api_key", key.trim()).apply()
    fun getApiKey(): String? = prefs.getString("gemini_api_key", null)
    fun hasKey(): Boolean = !getApiKey().isNullOrBlank()
    fun clearKey() = prefs.edit().clear().apply()
}

3. Sandboxed Compilation Toolchain (AndroidCompiler.kt)
Provide an in-app toolchain that compiles Java source files to .class bytecode and extracts compile diagnostics directly on-device.
package com.agentide.app.compiler

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

data class CompilationResult(val isSuccess: Boolean, val diagnostics: String)

class AndroidCompiler(private val context: Context) {
    fun compileJavaWorkspace(workspaceDir: File): CompilationResult {
        val srcDir = File(workspaceDir, "src")
        val binDir = File(workspaceDir, "bin").apply { mkdirs() }
        
        val sourceFiles = srcDir.walkTopDown()
            .filter { it.extension == "java" }
            .map { it.absolutePath }
            .toList()

        if (sourceFiles.isEmpty()) {
            return CompilationResult(true, "No Java files found to compile.")
        }

        val outputWriter = StringWriter()
        val printWriter = PrintWriter(outputWriter)

        val args = mutableListOf(
            "-17",
            "-d", binDir.absolutePath,
            "-sourcepath", srcDir.absolutePath
        ).apply { addAll(sourceFiles) }.toTypedArray()

        val success = org.eclipse.jdt.core.compiler.batch.BatchCompiler.compile(
            args, printWriter, printWriter, null
        )

        return CompilationResult(
            isSuccess = success,
            diagnostics = outputWriter.toString().ifEmpty { if (success) "Compilation succeeded cleanly." else "Compilation failed with unknown error." }
        )
    }
}

4. Agent Tool Declarations & Engine (GeminiDevAgent.kt)
Expose developer operations (read_file, write_file, list_workspace, run_build, patch_file) as schema tools to Gemini.
package com.agentide.app.agent

import com.agentide.app.compiler.AndroidCompiler
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.Schema
import com.google.ai.client.generativeai.type.content
import com.google.ai.client.generativeai.type.defineFunction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import java.io.File

sealed class AgentState {
    data class Thinking(val step: Int) : AgentState()
    data class ToolExecution(val toolName: String, val params: String) : AgentState()
    data class Success(val finalSummary: String) : AgentState()
    data class Error(val message: String) : AgentState()
}

class GeminiDevAgent(
    apiKey: String,
    private val workspaceRoot: File,
    private val compiler: AndroidCompiler
) {
    private val tools = listOf(
        defineFunction("read_file", "Reads source file content", listOf(Schema.str("filePath", "Relative path"))),
        defineFunction("write_file", "Overwrites or creates file", listOf(Schema.str("filePath", "Relative path"), Schema.str("content", "New content"))),
        defineFunction("list_workspace", "Lists all project files", emptyList()),
        defineFunction("run_build", "Executes compiler and returns compilation errors/warnings", emptyList())
    )

    private val model = GenerativeModel(
        modelName = "gemini-1.5-pro",
        apiKey = apiKey,
        tools = tools,
        systemInstruction = content {
            text(
                "You are an expert autonomous software engineer working directly in a mobile IDE workspace. " +
                "When assigned a coding objective or bug fix: " +
                "1. Inspect existing files using 'list_workspace' and 'read_file'. " +
                "2. Apply precise modifications via 'write_file'. " +
                "3. ALWAYS verify changes by calling 'run_build'. If errors are reported, fix them iteratively. " +
                "4. Only produce a final natural response when build passes."
            )
        }
    )

    fun runAgenticTask(userGoal: String, maxIterations: Int = 10): Flow<AgentState> = flow {
        val chat = model.startChat()
        var currentResponse = chat.sendMessage(userGoal)

        for (step in 1..maxIterations) {
            emit(AgentState.Thinking(step))
            val functionCall = currentResponse.functionCalls.firstOrNull()

            if (functionCall == null) {
                emit(AgentState.Success(currentResponse.text ?: "Task finished."))
                return@flow
            }

            emit(AgentState.ToolExecution(functionCall.name, functionCall.args.toString()))
            val resultJson = executeTool(functionCall.name, functionCall.args)

            currentResponse = chat.sendMessage(content("function") {
                part(functionCall.name, resultJson)
            })
        }
        emit(AgentState.Error("Agent reached maximum step limit without concluding."))
    }

    private fun executeTool(name: String, args: Map<String, String>): JSONObject {
        val json = JSONObject()
        when (name) {
            "list_workspace" -> {
                val files = workspaceRoot.walkTopDown()
                    .filter { it.isFile }
                    .map { it.relativeTo(workspaceRoot).path }
                    .toList()
                json.put("status", "ok")
                json.put("files", files)
            }
            "read_file" -> {
                val file = File(workspaceRoot, args["filePath"] ?: "")
                if (file.exists()) {
                    json.put("status", "ok")
                    json.put("content", file.readText())
                } else {
                    json.put("status", "error")
                    json.put("message", "File not found: ${args["filePath"]}")
                }
            }
            "write_file" -> {
                val target = File(workspaceRoot, args["filePath"] ?: "")
                target.parentFile?.mkdirs()
                target.writeText(args["content"] ?: "")
                json.put("status", "ok")
                json.put("bytesWritten", target.length())
            }
            "run_build" -> {
                val result = compiler.compileJavaWorkspace(workspaceRoot)
                json.put("build_success", result.isSuccess)
                json.put("diagnostics", result.diagnostics)
            }
            else -> {
                json.put("status", "error")
                json.put("message", "Tool $name not implemented")
            }
        }
        return json
    }
}

5. UI Layer & Editor Bridge (MainActivity.kt)
Connect the Compose UI with the sora-editor Android View, workspace tree, and live agent chat panel.
package com.agentide.app.ui

import android.graphics.Typeface
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.agentide.app.agent.AgentState
import com.agentide.app.agent.GeminiDevAgent
import com.agentide.app.compiler.AndroidCompiler
import com.agentide.app.security.EncryptedConfigManager
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.langs.java.JavaLanguage
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var configManager: EncryptedConfigManager
    private lateinit var workspaceDir: File
    private lateinit var compiler: AndroidCompiler

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configManager = EncryptedConfigManager(this)
        workspaceDir = File(filesDir, "project_workspace").apply { mkdirs() }
        compiler = AndroidCompiler(this)

        // Seed basic file if empty
        val sample = File(workspaceDir, "src/Main.java")
        if (!sample.exists()) {
            sample.parentFile?.mkdirs()
            sample.writeText("public class Main {\n    public static void main(String[] args) {\n        System.out.println(\"Hello Autonomous IDE\");\n    }\n}")
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                IdeAppRoot(
                    configManager = configManager,
                    workspaceDir = workspaceDir,
                    compiler = compiler
                )
            }
        }
    }
}

@Composable
fun IdeAppRoot(
    configManager: EncryptedConfigManager,
    workspaceDir: File,
    compiler: AndroidCompiler
) {
    var apiKey by remember { mutableStateOf(configManager.getApiKey()) }

    if (apiKey.isNullOrBlank()) {
        ApiKeySetupScreen { inputKey ->
            configManager.saveApiKey(inputKey)
            apiKey = inputKey
        }
    } else {
        val agent = remember(apiKey) {
            GeminiDevAgent(apiKey!!, workspaceDir, compiler)
        }
        IdeMainDashboard(workspaceDir, agent, compiler)
    }
}

@Composable
fun IdeMainDashboard(
    workspaceDir: File,
    agent: GeminiDevAgent,
    compiler: AndroidCompiler
) {
    var activeFile by remember { mutableStateOf(File(workspaceDir, "src/Main.java")) }
    var fileContent by remember { mutableStateOf(if (activeFile.exists()) activeFile.readText() else "") }
    var promptInput by remember { mutableStateOf("") }
    val logs = remember { mutableStateListOf<String>() }
    val coroutineScope = rememberCoroutineScope()
    var isRunning by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF1E1E1E))) {
        // Top Action Bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "Workspace: ${activeFile.name}", color = Color.White)
            IconButton(onClick = {
                val res = compiler.compileJavaWorkspace(workspaceDir)
                logs.add("Manual Build -> Success: ${res.isSuccess}\n${res.diagnostics}")
            }) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Run Build", tint = Color.Green)
            }
        }

        // Code Editor
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    CodeEditor(ctx).apply {
                        typefaceText = Typeface.MONOSPACE
                        setEditorLanguage(JavaLanguage())
                        setText(fileContent)
                    }
                },
                update = { editor ->
                    if (editor.text.toString() != fileContent) {
                        editor.setText(fileContent)
                    }
                }
            )
        }

        // Logs and Agent Feed
        LazyColumn(
            modifier = Modifier.height(140.dp).fillMaxWidth().background(Color(0xFF121212)).padding(6.dp)
        ) {
            items(logs) { item ->
                Text(text = item, color = Color(0xFF00FF66), style = MaterialTheme.typography.bodySmall)
            }
        }

        // Agent Input Console
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = promptInput,
                onValueChange = { promptInput = it },
                placeholder = { Text("Give task to Agent (e.g. 'Add a bubble sort method and test')") },
                modifier = Modifier.weight(1f),
                enabled = !isRunning
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                enabled = !isRunning && promptInput.isNotBlank(),
                onClick = {
                    val task = promptInput
                    promptInput = ""
                    isRunning = true
                    coroutineScope.launch {
                        logs.add("Task: $task")
                        agent.runAgenticTask(task).collect { state ->
                            when (state) {
                                is AgentState.Thinking -> logs.add("[Agent] Step ${state.step} thinking...")
                                is AgentState.ToolExecution -> logs.add("[Tool] Executing ${state.toolName}")
                                is AgentState.Success -> {
                                    logs.add("[Complete] ${state.finalSummary}")
                                    if (activeFile.exists()) fileContent = activeFile.readText()
                                    isRunning = false
                                }
                                is AgentState.Error -> {
                                    logs.add("[Error] ${state.message}")
                                    isRunning = false
                                }
                            }
                        }
                    }
                }
            ) {
                Icon(Icons.Default.Send, contentDescription = "Execute", tint = Color.Cyan)
            }
        }
    }
}

@Composable
fun ApiKeySetupScreen(onKeySaved: (String) -> Unit) {
    var key by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Setup Gemini Pro Key", style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(16.dp))
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            label = { Text("Gemini API Key") },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(
            onClick = { onKeySaved(key) },
            enabled = key.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Encrypted Key & Launch")
        }
    }
}

Instructions for the Implementing Agent
 * Initialize Project: Create the Android project using Kotlin DSL and target Android 15 (API 35).
 * Setup Dependencies: Copy the Gradle block and sync with Maven Central.
 * Security: Implement EncryptedConfigManager ensuring zero plaintext tokens are committed to source control.
 * Toolchain Integration: Bind Eclipse ECJ compilation logic into AndroidCompiler for offline Java diagnostics.
 * ReAct Loop: Implement GeminiDevAgent with recursive/multi-turn tool execution (read_file, write_file, list_workspace, run_build).
 * Compose Interface: Embed sora-editor inside Compose AndroidView, wiring dynamic file-reloading when the agent writes to the workspace.
 * 
