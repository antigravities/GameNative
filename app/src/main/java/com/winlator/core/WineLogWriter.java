package com.winlator.core;

import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Writes the output of Wine and the emulators to a log file. New lines are synced to disk within a second,
 * so the log is still there if the device loses power or the kernel crashes. The file stays open for the
 * whole session, and is closed when the next one starts.
 */
public class WineLogWriter implements Closeable {
    private static final String TAG = "WineLogWriter";
    public static final String CURRENT_LOG = "wine_debug.log";
    /** Logs of earlier launches, wine_debug.1.log being the most recent. */
    static final int MAX_OLD_LOGS = 4;
    /** Older logs beyond this many bytes in total are deleted, except the most recent one. */
    static final long MAX_OLD_BYTES = 200L * 1024 * 1024;
    private static final long SYNC_DELAY_MS = 1000;

    private static final ScheduledThreadPoolExecutor syncExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "WineLogSync");
        thread.setDaemon(true);
        return thread;
    });
    static {
        syncExecutor.setKeepAliveTime(10, TimeUnit.SECONDS);
        syncExecutor.allowCoreThreadTimeOut(true);
    }

    private static WineLogWriter openWriter;

    private final FileOutputStream outStream;
    private final AtomicBoolean syncScheduled = new AtomicBoolean(false);
    private boolean failed = false;
    private String header;

    private WineLogWriter(File file, String header) throws IOException {
        outStream = new FileOutputStream(file);
        this.header = header;
    }

    /**
     * Starts wine_debug.log in the given directory, keeping the previous ones as wine_debug.1.log and so on.
     * The header is written before the first line, so a launch without any output leaves the log empty.
     */
    public static WineLogWriter startCurrent(File dir, String header) {
        closeOpenWriter();
        rotate(dir, MAX_OLD_BYTES);
        return start(new File(dir, CURRENT_LOG), header);
    }

    /** Starts a new log file, replacing it if it exists. Returns null if it can't be written. */
    public static WineLogWriter start(File file) {
        return start(file, null);
    }

    private static synchronized WineLogWriter start(File file, String header) {
        closeOpenWriter();
        File dir = file.getParentFile();
        if (dir != null) dir.mkdirs();
        file.delete();
        try {
            openWriter = new WineLogWriter(file, header);
        }
        catch (IOException e) {
            Log.e(TAG, "Could not start " + file + ": " + e);
        }
        return openWriter;
    }

    private static synchronized void closeOpenWriter() {
        if (openWriter != null) openWriter.close();
        openWriter = null;
    }

    static String oldLogName(int age) {
        return "wine_debug." + age + ".log";
    }

    static void rotate(File dir, long maxOldBytes) {
        File current = new File(dir, CURRENT_LOG);
        // An empty log has nothing to compare against, so it shouldn't push out one that does.
        if (current.length() == 0) return;

        new File(dir, oldLogName(MAX_OLD_LOGS)).delete();
        for (int age = MAX_OLD_LOGS - 1; age >= 1; age--) {
            new File(dir, oldLogName(age)).renameTo(new File(dir, oldLogName(age + 1)));
        }
        current.renameTo(new File(dir, oldLogName(1)));

        long total = 0;
        for (int age = 1; age <= MAX_OLD_LOGS; age++) {
            File old = new File(dir, oldLogName(age));
            total += old.length();
            if (age > 1 && total > maxOldBytes) old.delete();
        }
    }

    /** Never throws: this runs on the thread that drains the game's output, and the game hangs if that stops. */
    public synchronized void append(String line) {
        try {
            String text = (header != null ? header + "\n" : "") + line + "\n";
            outStream.write(text.getBytes(StandardCharsets.UTF_8));
            header = null;
        }
        catch (IOException e) {
            if (!failed) Log.w(TAG, "Could not write to the log: " + e);
            failed = true;
            return;
        }
        if (syncScheduled.compareAndSet(false, true)) {
            syncExecutor.schedule(() -> {
                // Cleared first, so a line written during the sync schedules another one.
                syncScheduled.set(false);
                sync();
            }, SYNC_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void sync() {
        try {
            outStream.getFD().sync();
        }
        catch (IOException e) {
            // Closed in the meantime, which synced it.
        }
    }

    @Override
    public void close() {
        sync();
        try {
            outStream.close();
        }
        catch (IOException e) {
            Log.w(TAG, "Could not close the log: " + e);
        }
    }
}
