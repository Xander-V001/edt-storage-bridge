package org.xander.edt.storagebridge.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Minimal runner for the official Git command line. Output and errors go to
 * separate temporary files (stderr warnings never corrupt parsed output);
 * optional stdin is passed as bytes; extra environment variables (for
 * example GIT_INDEX_FILE) apply to this process only.
 */
public final class GitCli {

    private static final int MAX_BYTES = 128 * 1024 * 1024;

    public record Result(int exit, byte[] output, String error) {}

    private GitCli() {}

    public static byte[] run(Path dir, Map<String, String> env, byte[] stdin,
            String... args) throws IOException, InterruptedException {
        Result r = exec(dir, env, stdin, args);
        if (r.exit() != 0) {
            String e = r.error().strip();
            if (e.length() > 400) e = e.substring(0, 400);
            throw new IOException("git " + args[0] + " завершился с кодом " + r.exit()
                + (e.isEmpty() ? "" : ": " + e));
        }
        return r.output();
    }

    public static String text(Path dir, String... args)
            throws IOException, InterruptedException {
        return new String(run(dir, Map.of(), null, args), StandardCharsets.UTF_8).strip();
    }

    public static Result exec(Path dir, Map<String, String> env, byte[] stdin,
            String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<String>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.add("-c");
        cmd.add("core.quotepath=false");
        // Windows: configuration object names make paths longer than 260
        // characters (observed on the converted ZUP sources, 16.12.2026).
        cmd.add("-c");
        cmd.add("core.longpaths=true");
        java.util.Collections.addAll(cmd, args);
        Path out = Files.createTempFile("edt-storage-git-", ".out");
        Path err = Files.createTempFile("edt-storage-git-", ".err");
        Path in = null;
        Process process = null;
        try {
            var builder = new ProcessBuilder(cmd)
                .redirectOutput(out.toFile()).redirectError(err.toFile());
            if (stdin != null) {
                in = Files.createTempFile("edt-storage-git-", ".in");
                Files.write(in, stdin);
                builder.redirectInput(in.toFile());
            }
            if (env != null) builder.environment().putAll(env);
            try {
                process = builder.start();
            } catch (IOException start) {
                int length = cmd.stream().mapToInt(a -> a.length() + 3).sum();
                throw new IOException("Не удалось запустить git " + args[0]
                    + " (аргументов: " + cmd.size() + ", длина командной строки: "
                    + length + "): " + start.getMessage(), start);
            }
            if (stdin == null) process.getOutputStream().close();
            if (!process.waitFor(30, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                throw new IOException("Истекло время выполнения git " + args[0]);
            }
            if (Files.size(out) > MAX_BYTES) {
                throw new IOException("Слишком большой вывод git " + args[0]);
            }
            String error = Files.size(err) > 64 * 1024 ? ""
                : Files.readString(err, StandardCharsets.UTF_8);
            return new Result(process.exitValue(), Files.readAllBytes(out), error);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(out);
            Files.deleteIfExists(err);
            if (in != null) Files.deleteIfExists(in);
        }
    }

    /** Split NUL-terminated records (git -z output). */
    public static List<String> nul(byte[] data) {
        var result = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                if (i > start) {
                    result.add(new String(data, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        return result;
    }
}
