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
