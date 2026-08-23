Technical Specification & Implementation Guide: Java-Based Gemini Agentic Mobile IDE
Overview
This specification details the creation of a standalone, open-source Android IDE APK written in pure Java (using classic XML layouts / Android Views). It includes an on-device code editor, an encrypted Android KeyStore vault for the Gemini API key, an in-process Java compiler (Eclipse ECJ), and an autonomous ReAct (Reason + Act) agent loop communicating with the Gemini Developer API via OkHttp.
1. Project Configuration & Gradle Dependencies
In app/build.gradle:
plugins {
    id 'com.android.application'
}

android {
    namespace 'com.agentide.javaide'
    compileSdk 35

    defaultConfig {
        applicationId "com.agentide.javaide"
        minSdk 26
        targetSdk 35
        versionCode 1
        versionName "1.0.0"
    }

    buildFeatures {
        viewBinding true
    }

    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
    }
}

dependencies {
    // AndroidX & UI
    implementation 'androidx.appcompat:appcompat:1.7.0'
    implementation 'com.google.android.material:material:1.12.0'
    implementation 'androidx.constraintlayout:constraintlayout:2.1.4'

    // Security & Encrypted SharedPreferences
    implementation 'androidx.security:security-crypto:1.1.0-alpha06'

    // Sora Code Editor & Java Language Pack
    implementation platform('io.github.Rosemoe.sora-editor:bom:0.23.4')
    implementation 'io.github.Rosemoe.sora-editor:editor'
    implementation 'io.github.Rosemoe.sora-editor:language-java'

    // HTTP Client & JSON Parsing
    implementation 'com.squareup.okhttp3:okhttp:4.12.0'
    implementation 'org.json:json:20240303'

    // Eclipse Compiler for Java (ECJ) for on-device compilation
    implementation 'org.eclipse.jdt:ecj:3.38.0'
}

2. Encrypted API Key Storage (SecureConfigManager.java)
Manages hardware-backed AES-256 GCM encryption via Android KeyStore to prevent token leakage.
package com.agentide.javaide.security;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import java.io.IOException;
import java.security.GeneralSecurityException;

public class SecureConfigManager {
    private static final String PREFS_NAME = "agent_secure_vault.enc";
    private static final String KEY_GEMINI_API = "gemini_api_key";
    private SharedPreferences prefs;

    public SecureConfigManager(Context context) {
        try {
            MasterKey masterKey = new MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build();

            prefs = EncryptedSharedPreferences.create(
                    context,
                    PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            );
        } catch (GeneralSecurityException | IOException e) {
            e.printStackTrace();
        }
    }

    public void saveApiKey(String key) {
        if (prefs != null && key != null) {
            prefs.edit().putString(KEY_GEMINI_API, key.trim()).apply();
        }
    }

    public String getApiKey() {
        return prefs != null ? prefs.getString(KEY_GEMINI_API, null) : null;
    }

    public boolean hasApiKey() {
        String key = getApiKey();
        return key != null && !key.trim().isEmpty();
    }
}

3. On-Device Compiler Engine (JavaWorkspaceCompiler.java)
Uses Eclipse ECJ to parse, type-check, and compile .java files directly into .class bytecode in the sandbox, returning compiler diagnostics.
package com.agentide.javaide.compiler;

import org.eclipse.jdt.core.compiler.batch.BatchCompiler;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

public class JavaWorkspaceCompiler {

    public static class CompileResult {
        public final boolean isSuccess;
        public final String diagnostics;

        public CompileResult(boolean isSuccess, String diagnostics) {
            this.isSuccess = isSuccess;
            this.diagnostics = diagnostics;
        }
    }

    public CompileResult compile(File workspaceRoot) {
        File srcDir = new File(workspaceRoot, "src");
        File binDir = new File(workspaceRoot, "bin");
        if (!binDir.exists()) binDir.mkdirs();

        List<File> sourceFiles = new ArrayList<>();
        collectJavaFiles(srcDir, sourceFiles);

        if (sourceFiles.isEmpty()) {
            return new CompileResult(true, "No .java source files found in /src.");
        }

        List<String> commandArgs = new ArrayList<>();
        commandArgs.add("-17");
        commandArgs.add("-d");
        commandArgs.add(binDir.getAbsolutePath());
        commandArgs.add("-sourcepath");
        commandArgs.add(srcDir.getAbsolutePath());

        for (File f : sourceFiles) {
            commandArgs.add(f.getAbsolutePath());
        }

        StringWriter out = new StringWriter();
        PrintWriter printWriter = new PrintWriter(out);

        boolean success = BatchCompiler.compile(
                commandArgs.toArray(new String[0]),
                printWriter,
                printWriter,
                null
        );

        String logOutput = out.toString();
        if (logOutput.trim().isEmpty()) {
            logOutput = success ? "Compilation Succeeded (0 errors)." : "Compilation failed.";
        }

        return new CompileResult(success, logOutput);
    }

    private void collectJavaFiles(File dir, List<File> accumulator) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) {
                collectJavaFiles(file, accumulator);
            } else if (file.getName().endsWith(".java")) {
                accumulator.add(file);
            }
        }
    }
}

4. Agent Tool-Calling Engine (GeminiDevAgent.java)
Orchestrates the ReAct execution loop using Gemini REST endpoint generateContent with structured Tool Declarations (read_file, write_file, list_workspace, run_build).
package com.agentide.javaide.agent;

import com.agentide.javaide.compiler.JavaWorkspaceCompiler;
import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

public class GeminiDevAgent {

    public interface AgentCallback {
        void onThinking(int step);
        void onToolExecute(String toolName, String details);
        void onComplete(String finalSummary);
        void onError(String errorMessage);
    }

    private final String apiKey;
    private final File workspaceRoot;
    private final JavaWorkspaceCompiler compiler;
    private final OkHttpClient httpClient;
    private final JSONArray conversationHistory;

    public GeminiDevAgent(String apiKey, File workspaceRoot, JavaWorkspaceCompiler compiler) {
        this.apiKey = apiKey;
        this.workspaceRoot = workspaceRoot;
        this.compiler = compiler;
        this.conversationHistory = new JSONArray();
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build();
    }

    public void executeTask(String prompt, AgentCallback callback) {
        new Thread(() -> {
            try {
                // Initialize user turn
                JSONObject userTurn = new JSONObject();
                userTurn.put("role", "user");
                JSONArray userParts = new JSONArray();
                userParts.put(new JSONObject().put("text", prompt));
                userTurn.put("parts", userParts);
                conversationHistory.put(userTurn);

                int maxIterations = 10;
                for (int step = 1; step <= maxIterations; step++) {
                    callback.onThinking(step);

                    JSONObject requestBody = buildGeminiRequestBody();
                    String responseJsonStr = postToGemini(requestBody);
                    JSONObject geminiResponse = new JSONObject(responseJsonStr);

                    if (!geminiResponse.has("candidates")) {
                        callback.onError("Gemini API Error: " + responseJsonStr);
                        return;
                    }

                    JSONObject candidate = geminiResponse.getJSONArray("candidates").getJSONObject(0);
                    JSONObject content = candidate.getJSONObject("content");
                    JSONArray parts = content.getJSONArray("parts");

                    conversationHistory.put(content); // record model turn

                    JSONObject functionCall = null;
                    String modelText = null;

                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject part = parts.getJSONObject(i);
                        if (part.has("functionCall")) {
                            functionCall = part.getJSONObject("functionCall");
                            break;
                        } else if (part.has("text")) {
                            modelText = part.getString("text");
                        }
                    }

                    // If no function call, task finished
                    if (functionCall == null) {
                        callback.onComplete(modelText != null ? modelText : "Task completed.");
                        return;
                    }

                    String fnName = functionCall.getString("name");
                    JSONObject fnArgs = functionCall.optJSONObject("args");
                    callback.onToolExecute(fnName, fnArgs != null ? fnArgs.toString() : "{}");

                    JSONObject executionOutput = handleLocalTool(fnName, fnArgs);

                    // Add function response turn
                    JSONObject funcResponseTurn = new JSONObject();
                    funcResponseTurn.put("role", "function");
                    JSONArray fParts = new JSONArray();
                    JSONObject fPart = new JSONObject();
                    JSONObject fCallResponse = new JSONObject();
                    fCallResponse.put("name", fnName);
                    fCallResponse.put("response", executionOutput);
                    fPart.put("functionResponse", fCallResponse);
                    fParts.put(fPart);
                    funcResponseTurn.put("parts", fParts);

                    conversationHistory.put(funcResponseTurn);
                }

                callback.onError("Reached step limit without completing task.");
            } catch (Exception e) {
                callback.onError("Execution exception: " + e.getMessage());
            }
        }).start();
    }

    private JSONObject handleLocalTool(String name, JSONObject args) {
        JSONObject result = new JSONObject();
        try {
            switch (name) {
                case "list_workspace":
                    JSONArray filesArray = new JSONArray();
                    scanDir(workspaceRoot, workspaceRoot, filesArray);
                    result.put("status", "ok");
                    result.put("files", filesArray);
                    break;

                case "read_file":
                    String relPath = args.getString("filePath");
                    File targetRead = new File(workspaceRoot, relPath);
                    if (targetRead.exists()) {
                        String content = new String(Files.readAllBytes(targetRead.toPath()), StandardCharsets.UTF_8);
                        result.put("status", "ok");
                        result.put("content", content);
                    } else {
                        result.put("status", "error");
                        result.put("message", "File does not exist: " + relPath);
                    }
                    break;

                case "write_file":
                    String writePath = args.getString("filePath");
                    String writeContent = args.getString("content");
                    File targetWrite = new File(workspaceRoot, writePath);
                    if (targetWrite.getParentFile() != null) targetWrite.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(targetWrite)) {
                        fos.write(writeContent.getBytes(StandardCharsets.UTF_8));
                    }
                    result.put("status", "ok");
                    result.put("message", "File written successfully.");
                    break;

                case "run_build":
                    JavaWorkspaceCompiler.CompileResult buildRes = compiler.compile(workspaceRoot);
                    result.put("isSuccess", buildRes.isSuccess);
                    result.put("diagnostics", buildRes.diagnostics);
                    break;

                default:
                    result.put("status", "error");
                    result.put("message", "Unknown tool: " + name);
                    break;
            }
        } catch (Exception e) {
            try {
                result.put("status", "error");
                result.put("message", e.getMessage());
            } catch (Exception ignored) {}
        }
        return result;
    }

    private void scanDir(File root, File current, JSONArray array) {
        File[] list = current.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                scanDir(root, f, array);
            } else {
                array.put(root.toURI().relativize(f.toURI()).getPath());
            }
        }
    }

    private JSONObject buildGeminiRequestBody() throws Exception {
        JSONObject root = new JSONObject();

        // System Instruction
        JSONObject systemInstruction = new JSONObject();
        JSONArray sysParts = new JSONArray();
        sysParts.put(new JSONObject().put("text",
                "You are an expert autonomous software engineer working directly in a mobile IDE workspace. " +
                "You inspect code using 'list_workspace' and 'read_file', modify code using 'write_file', " +
                "and ALWAYS verify changes using 'run_build'. Fix compile errors iteratively before finishing."));
        systemInstruction.put("parts", sysParts);
        root.put("system_instruction", systemInstruction);

        // Tool Declarations
        JSONArray toolsArray = new JSONArray();
        JSONObject functionDeclarations = new JSONObject();
        JSONArray declList = new JSONArray();

        declList.put(createToolSchema("list_workspace", "Lists all source files in workspace", new JSONObject()));
        declList.put(createToolSchema("read_file", "Reads file contents",
                new JSONObject().put("type", "OBJECT")
                        .put("properties", new JSONObject().put("filePath", new JSONObject().put("type", "STRING").put("description", "Relative path to file")))
                        .put("required", new JSONArray().put("filePath"))));
        declList.put(createToolSchema("write_file", "Creates or updates a file",
                new JSONObject().put("type", "OBJECT")
                        .put("properties", new JSONObject().put("filePath", new JSONObject().put("type", "STRING")).put("content", new JSONObject().put("type", "STRING")))
                        .put("required", new JSONArray().put("filePath").put("content"))));
        declList.put(createToolSchema("run_build", "Compiles Java workspace and returns compiler diagnostics", new JSONObject()));

        functionDeclarations.put("function_declarations", declList);
        toolsArray.put(functionDeclarations);
        root.put("tools", toolsArray);

        // History
        root.put("contents", conversationHistory);
        return root;
    }

    private JSONObject createToolSchema(String name, String desc, JSONObject parameters) throws Exception {
        JSONObject tool = new JSONObject();
        tool.put("name", name);
        tool.put("description", desc);
        if (parameters.length() > 0) {
            tool.put("parameters", parameters);
        }
        return tool;
    }

    private String postToGemini(JSONObject body) throws IOException {
        String url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-pro:generateContent?key=" + apiKey;
        RequestBody requestBody = RequestBody.create(body.toString(), MediaType.parse("application/json; charset=utf-8"));

        Request request = new Request.Builder()
                .url(url)
                .post(requestBody)
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() && response.body() != null) {
                return response.body().string();
            }
            return response.body() != null ? response.body().string() : "{}";
        }
    }
}

5. UI Layouts & Main Activity
res/layout/activity_main.xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:background="#1E1E1E">

    <!-- Top Toolbar -->
    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="horizontal"
        android:padding="8dp"
        android:gravity="center_vertical"
        android:background="#252526">

        <TextView
            android:id="@+id/tvCurrentFile"
            android:layout_width="0dp"
            android:layout_height="wrap_content"
            android:layout_weight="1"
            android:text="src/Main.java"
            android:textColor="#FFFFFF"
            android:textStyle="bold" />

        <Button
            android:id="@+id/btnBuild"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="Build"
            android:backgroundTint="#2E7D32" />
    </LinearLayout>

    <!-- Code Editor -->
    <io.github.rosemoe.sora.widget.CodeEditor
        android:id="@+id/codeEditor"
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:layout_weight="1" />

    <!-- Terminal Output -->
    <ScrollView
        android:layout_width="match_parent"
        android:layout_height="120dp"
        android:background="#121212"
        android:padding="6dp">

        <TextView
            android:id="@+id/tvLogs"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:fontFamily="monospace"
            android:text="[Ready] Workspace Initialized."
            android:textColor="#00FF66"
            android:textSize="12sp" />
    </ScrollView>

    <!-- Prompt Bar -->
    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="horizontal"
        android:padding="8dp"
        android:background="#2D2D30">

        <EditText
            android:id="@+id/etPrompt"
            android:layout_width="0dp"
            android:layout_height="wrap_content"
            android:layout_weight="1"
            android:hint="Ask Gemini agent to add features/fix code..."
            android:textColor="#FFFFFF"
            android:textColorHint="#888888"
            android:background="@android:color/transparent" />

        <Button
            android:id="@+id/btnSend"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="Run"
            android:backgroundTint="#007ACC" />
    </LinearLayout>
</LinearLayout>

MainActivity.java
package com.agentide.javaide;

import android.content.DialogInterface;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.agentide.javaide.agent.GeminiDevAgent;
import com.agentide.javaide.compiler.JavaWorkspaceCompiler;
import com.agentide.javaide.databinding.ActivityMainBinding;
import com.agentide.javaide.security.SecureConfigManager;

import io.github.rosemoe.sora.langs.java.JavaLanguage;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class MainActivity extends AppCompatActivity {

    private ActivityMainBinding binding;
    private SecureConfigManager configManager;
    private JavaWorkspaceCompiler compiler;
    private GeminiDevAgent agent;
    private File workspaceRoot;
    private File activeFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        configManager = new SecureConfigManager(this);
        compiler = new JavaWorkspaceCompiler();
        workspaceRoot = new File(getFilesDir(), "workspace");
        if (!workspaceRoot.exists()) workspaceRoot.mkdirs();

        setupEditor();
        seedWorkspace();

        if (!configManager.hasApiKey()) {
            promptApiKeyDialog();
        } else {
            initAgent(configManager.getApiKey());
        }

        binding.btnBuild.setOnClickListener(v -> {
            saveCurrentFile();
            JavaWorkspaceCompiler.CompileResult res = compiler.compile(workspaceRoot);
            appendLog("\n--- Manual Build ---\n" + res.diagnostics);
        });

        binding.btnSend.setOnClickListener(v -> {
            String prompt = binding.etPrompt.getText().toString().trim();
            if (prompt.isEmpty() || agent == null) return;

            saveCurrentFile();
            binding.btnSend.setEnabled(false);
            appendLog("\n[User Goal]: " + prompt);
            binding.etPrompt.setText("");

            agent.executeTask(prompt, new GeminiDevAgent.AgentCallback() {
                @Override
                public void onThinking(int step) {
                    runOnUiThread(() -> appendLog("[Agent] Step " + step + ": Thinking & analyzing..."));
                }

                @Override
                public void onToolExecute(String toolName, String details) {
                    runOnUiThread(() -> appendLog("[Agent Tool]: " + toolName + " -> " + details));
                }

                @Override
                public void onComplete(String finalSummary) {
                    runOnUiThread(() -> {
                        appendLog("[Agent Finished]:\n" + finalSummary);
                        binding.btnSend.setEnabled(true);
                        reloadActiveFile();
                    });
                }

                @Override
                public void onError(String errorMessage) {
                    runOnUiThread(() -> {
                        appendLog("[Error]: " + errorMessage);
                        binding.btnSend.setEnabled(true);
                    });
                }
            });
        });
    }

    private void setupEditor() {
        binding.codeEditor.setTypefaceText(Typeface.MONOSPACE);
        binding.codeEditor.setEditorLanguage(new JavaLanguage());
    }

    private void seedWorkspace() {
        File src = new File(workspaceRoot, "src");
        src.mkdirs();
        activeFile = new File(src, "Main.java");
        if (!activeFile.exists()) {
            String initial = "public class Main {\n    public static void main(String[] args) {\n        System.out.println(\"Hello Autonomous Agent IDE!\");\n    }\n}";
            try (FileOutputStream fos = new FileOutputStream(activeFile)) {
                fos.write(initial.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        reloadActiveFile();
    }

    private void reloadActiveFile() {
        try {
            if (activeFile.exists()) {
                String content = new String(Files.readAllBytes(activeFile.toPath()), StandardCharsets.UTF_8);
                binding.codeEditor.setText(content);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void saveCurrentFile() {
        try (FileOutputStream fos = new FileOutputStream(activeFile)) {
            fos.write(binding.codeEditor.getText().toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void initAgent(String apiKey) {
        agent = new GeminiDevAgent(apiKey, workspaceRoot, compiler);
    }

    private void appendLog(String message) {
        binding.tvLogs.append("\n" + message);
    }

    private void promptApiKeyDialog() {
        final EditText input = new EditText(this);
        input.setHint("AIzaSy...");

        new AlertDialog.Builder(this)
                .setTitle("Configure Gemini API Key")
                .setMessage("Enter your Gemini API key to activate the autonomous coding agent. It will be encrypted locally.")
                .setView(input)
                .setCancelable(false)
                .setPositiveButton("Save", (dialog, which) -> {
                    String key = input.getText().toString().trim();
                    if (!key.isEmpty()) {
                        configManager.saveApiKey(key);
                        initAgent(key);
                        Toast.makeText(this, "Key encrypted and saved.", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }
}

Instructions for the Development Agent
 * Initialize Java Project: Create a standard Android Java application targeting API 35.
 * Configure Build: Add OkHttp, Sora Editor, Eclipse ECJ, and Jetpack Security dependencies to build.gradle.
 * Hardware Keystore: Implement SecureConfigManager.java ensuring the key is stored in AES-256 GCM encrypted shared preferences.
 * Compile Toolchain: Implement JavaWorkspaceCompiler.java with in-process ECJ execution to parse .java files into .class files and intercept logs.
 * Agent ReAct Loop: Implement GeminiDevAgent.java using OkHttp to run multi-turn tool loops with Gemini Pro.
 * UI Integration: Implement MainActivity.java and activity_main.xml to link the live code editor, log stream, and agent trigger buttons.
