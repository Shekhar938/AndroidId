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
