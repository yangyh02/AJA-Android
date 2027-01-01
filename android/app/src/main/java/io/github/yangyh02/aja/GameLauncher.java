package io.github.yangyh02.aja;

import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Shizuku UserService. No shell strings, file access, or generic command interface. */
public final class GameLauncher extends Binder {
    static final String DESCRIPTOR = "io.github.yangyh02.aja.VirtualSession";
    static final int START = FIRST_CALL_TRANSACTION, INPUT = START + 1, DESTROY = 16777115;
    static final int ACTIVITY = START + 2, CREATE = START + 3, REBIND = START + 4, RELEASE = START + 5;
    static final int CREATE_INDEPENDENT = START + 6;
    private final Context app;
    private final SessionDisplay screen = new SessionDisplay();
    private boolean ended;
    private volatile int target = -1, client = -1;
    private volatile String game;

    public GameLauncher() { this(null); }
    public GameLauncher(Context context) { app = context; }

    private synchronized void finishSession() {
        ended = true;
        target = client = -1;
        game = null;
        screen.close();
    }

    private static VirtualCommand execute(String[] args, int seconds) throws Exception {
        return run(args, seconds, -1, null);
    }

    private static VirtualCommand run(String[] args, int seconds, int id, String pkg) throws Exception {
        final boolean inspect = id > 0;
        final int limit = inspect ? 524289 : 8192;
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        try (InputStream in = process.getInputStream()) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            // A long exception can fill a pipe before the command exits.
            Thread drain = new Thread(() -> {
                byte[] bytes = new byte[1024];
                try {
                    int n;
                    while ((n = in.read(bytes)) != -1) {
                        int keep = Math.min(n, limit - output.size());
                        if (keep > 0) output.write(bytes, 0, keep);
                    }
                } catch (IOException ignored) { /* closed on process timeout */ }
            }, "aja-command-result");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(seconds, TimeUnit.SECONDS))
                return VirtualCommand.failed("系统命令超时 · " + seconds + " 秒");
            drain.join(600);
            if (drain.isAlive()) return VirtualCommand.failed("读取系统命令结果超时");
            String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
            if (inspect) {
                // Never return raw diagnostic text or arbitrary task IDs over Binder.
                if (process.exitValue() != 0) return VirtualCommand.failed("页面诊断退出码 " + process.exitValue());
                if (output.size() >= limit) return VirtualCommand.failed("页面诊断超过 512 KiB");
                return new VirtualCommand(true, GameTaskState.diagnostic(text, id, pkg));
            }
            return VirtualCommand.parse(process.exitValue(), text);
        } finally {
            process.destroy();
        }
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code == DESTROY) {
            try { finishSession(); }
            finally { System.exit(0); } // This process belongs only to this user service.
            return true;
        }
        if (code < START || code > CREATE_INDEPENDENT)
            return super.onTransact(code, data, reply, flags);
        data.enforceInterface(DESCRIPTOR);
        int caller = Binder.getCallingUid();
        boolean creating = code == CREATE || code == CREATE_INDEPENDENT;
        int created = 0;
        VirtualCommand result = VirtualCommand.failed("屏号或调用方与本次会话不符");
        try {
            int id = data.readInt();
            String selected = game;
            if (code == ACTIVITY && id > 0 && target == id
                    && client == caller && VirtualPolicy.game(selected)) {
                // Read-only diagnostics must never hold the input lock.
                String[] query = Build.VERSION.SDK_INT >= 35
                        ? new String[]{"/system/bin/dumpsys", "activity", "-p", selected, "-d", ""+id, "activities"}
                        : new String[]{"/system/bin/dumpsys", "activity", "-p", selected, "activities"};
                result = run(query, 3, id, selected);
            } else synchronized (this) {
                if (ended) {
                    result = VirtualCommand.failed("会话已结束");
                } else if (creating && id == -1 && client == -1 && !screen.allocated()) {
                    IBinder lease = data.readStrongBinder();
                    Surface output = Surface.CREATOR.createFromParcel(data);
                    // Run the permission check and display service lookup as this
                    // process, after capturing the original Binder caller above.
                    long identity = Binder.clearCallingIdentity();
                    try {
                        result = screen.open(app, caller, lease, this::finishSession, output,
                                code == CREATE_INDEPENDENT);
                        if (result.ok) created = screen.number();
                    } finally { Binder.restoreCallingIdentity(identity); }
                } else if (code == RELEASE && screen.matches(caller, id)) {
                    finishSession();
                    result = new VirtualCommand(true, "");
                } else if (code == REBIND && screen.matches(caller, id)) {
                    screen.replace(Surface.CREATOR.createFromParcel(data));
                    result = new VirtualCommand(true, "");
                } else if (screen.allocated() && (!screen.matches(caller, id) || !screen.valid())) {
                    result = VirtualCommand.failed("独立屏失效或会话不符");
                } else if (code == START && app != null && app.getApplicationInfo().uid != caller) {
                    result = VirtualCommand.failed("无法核对 AJA 调用方");
                } else if (code == START && client != -1) {
                    result = VirtualCommand.failed("Shizuku 服务仍绑定上次的虚拟屏 " + target);
                } else if (code == START && id > 0) {
                    String pkg = data.readString();
                    String activity = data.readString();
                    result = execute(VirtualPolicy.launch(id, pkg, activity, data.readInt() == 1), 8);
                    if (result.ok) {
                        game = pkg;
                        client = caller;
                        target = id;
                    }
                } else if (code == INPUT && id > 0 && target == id && client == caller) {
                    result = execute(VirtualPolicy.input(id, data.readInt(), data.readInt(),
                            data.readInt(), data.readInt(), data.readInt()), 5);
                }
            }
        } catch (Exception | LinkageError invalid) {
            result = VirtualCommand.failed("命令执行异常 · " + VirtualCommand.exception(invalid));
        }
        reply.writeNoException();
        reply.writeInt(creating ? created : result.ok ? 1 : 0);
        reply.writeString(result.detail);
        return true;
    }
}
