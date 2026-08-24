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
