package io.github.yangyh02.aja;

import java.util.Locale;

/** Responses to this app's own launch/input commands only. Never log a whole shell dump. */
final class VirtualCommand {
    final boolean ok;
    final String detail;

    VirtualCommand(boolean accepted, String message) {
        ok = accepted;
        detail = message;
    }

    static VirtualCommand failed(String reason) { return new VirtualCommand(false, reason); }

    boolean displayNotReady() {
        if (ok) return false;
        String reason = detail.toLowerCase(Locale.ROOT);
        if (reason.contains("denied") || reason.contains("security") || reason.contains("permission")) return false;
        return reason.contains("invalid display") || reason.contains("display not found")
                || reason.contains("display") && reason.contains("does not exist");
    }

    static String brief(String value) {
        if (value == null) return "";
        String clean = value.split("[\\r\\n]", 2)[0].replaceAll("\\p{Cntrl}", " ").trim()
                .replaceAll("(?:content|file|https?)://[^\\s]+", "…")
                .replaceAll("/(?:storage|sdcard|data)/[^\\s]+", "…");
        return clean.length() <= 200 ? clean : clean.substring(0, 200) + "…";
    }

    static String exception(Throwable problem) {
        return problem.getClass().getSimpleName() + " " + brief(problem.getMessage());
    }

    static VirtualCommand parse(int code, String output) {
        String error = "", warning = "", fallback = "";
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("Starting:") || line.startsWith("at ")) continue;
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("warning:")) {
                warning = line;
                continue;
            }
            if (lower.startsWith("error:") || lower.startsWith("error type ")
                    || lower.startsWith("security exception") || lower.contains("permission denial")
                    || lower.contains("permission denied") || lower.startsWith("unknown command")
                    || lower.startsWith("usage:") || lower.startsWith("exception occurred")
                    || lower.startsWith("cmd:") || lower.startsWith("java.") && lower.contains("exception")) {
                if (error.isEmpty() || error.startsWith("Exception occurred") || error.startsWith("Error type "))
                    error = line;
            }
            if (fallback.isEmpty()) fallback = line;
        }
        if (code != 0 || !error.isEmpty()) {
            String msg = !error.isEmpty() ? error : !fallback.isEmpty() ? fallback : "系统未提供错误信息";
            return failed("退出码 " + code + " · " + brief(msg));
        }
        return new VirtualCommand(true, brief(warning));
    }
}
