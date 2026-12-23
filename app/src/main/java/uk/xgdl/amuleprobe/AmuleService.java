package uk.xgdl.amuleprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.text.format.Formatter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class AmuleService extends Service {
    public static final String ACTION_STOP = "uk.xgdl.amuleprobe.STOP";
    public static final String ACTION_STOP_FOR_DATA_TRANSFER = "uk.xgdl.amuleprobe.STOP_FOR_DATA_TRANSFER";
    public static final String DATA_TRANSFER_STOPPED = "data_transfer_stopped";
    public static final String ACTION_RESTART_API = "uk.xgdl.amuleprobe.RESTART_API";
    public static final String ACTION_RESTART_CONFIGURATION = "uk.xgdl.amuleprobe.RESTART_CONFIGURATION";
    public static final String PREFS = "amule_runtime";
    public static final String READY = "ready";
    public static final String ADMIN_PASSWORD = "admin_password";
    private static final String EC_PASSWORD = "ec_password";
    public static final String REMOTE_ENABLED = "remote_enabled";
    public static final String REMOTE_HOST = "remote_host";
    public static final String REMOTE_PORT = "remote_port";
    public static final String LAST_ERROR = "last_error";

    private static final String TAG = "aMuleService";
    private static final String CHANNEL = "amule_core";
    private static final int NOTIFICATION_ID = 1;
    private static final int API_FAILURE_THRESHOLD = 3;
    private static final long HEALTH_CHECK_SECONDS = 5;
    private static final long STORAGE_CHECK_SECONDS = 60;
    private static final long BASE_RECOVERY_DELAY_MS = 5_000;
    private static final long MAX_RECOVERY_DELAY_MS = 5 * 60_000;
    private static final long LOW_STORAGE_THRESHOLD_BYTES = 1024L * 1024L * 1024L;

    private volatile Process daemon;
    private volatile Process api;
    private volatile boolean starting;
    private volatile boolean recoveringApi;
    private volatile boolean stopRequested;
    private volatile ScheduledExecutorService downloadExporter;
    private volatile ScheduledExecutorService healthMonitor;
    private volatile boolean coreReady;
    private volatile boolean lowStorage;
    private volatile long availableStorageBytes;
    private volatile String networkStatus = "Internet available · aMule is running";
    private volatile String lastNotificationText;
    private int apiUnhealthyChecks;
    private int recoveryFailures;
    private volatile long nextRecoveryAtMillis;
    private WifiManager.MulticastLock multicastLock;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("aMule-UPnP-discovery");
            multicastLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopCore();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_STOP_FOR_DATA_TRANSFER.equals(intent.getAction())) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(DATA_TRANSFER_STOPPED, false).apply();
            stopCore();
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(DATA_TRANSFER_STOPPED, true).apply();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        boolean restartConfiguration = intent != null
                && ACTION_RESTART_CONFIGURATION.equals(intent.getAction());
        stopRequested = false;

        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        watchDefaultNetwork();
        startHealthMonitor();

        if (restartConfiguration) {
            synchronized (this) {
                stopCore();
                stopRequested = false;
                Notification restartedNotification = buildNotification();
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIFICATION_ID, restartedNotification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIFICATION_ID, restartedNotification);
                }
                startHealthMonitor();
                starting = true;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(READY, false).putString(LAST_ERROR, "").apply();
                new Thread(this::startCore, "aMule-configuration-restart").start();
            }
            return START_STICKY;
        }

        if (intent != null && ACTION_RESTART_API.equals(intent.getAction())) {
            synchronized (this) {
                boolean remote = getSharedPreferences(PREFS, MODE_PRIVATE)
                        .getBoolean(REMOTE_ENABLED, false);
                if (remote || (daemon != null && daemon.isAlive())) {
                    nextRecoveryAtMillis = 0;
                    restartWebApiAfterFailure();
                }
            }
        }

        synchronized (this) {
            boolean remote = getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getBoolean(REMOTE_ENABLED, false);
            boolean runtimeMissing = remote
                    ? api == null || !api.isAlive()
                    : daemon == null || !daemon.isAlive();
            if (!starting && runtimeMissing) {
                starting = true;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(READY, false).putBoolean(DATA_TRANSFER_STOPPED, false)
                        .putString(LAST_ERROR, "").apply();
                new Thread(this::startCore, "aMule-startup").start();
            }
        }
        return START_STICKY;
    }

    private void startCore() {
        try {
            if (stopRequested) return;
            File config = new File(getFilesDir(), "amule");
            File downloads = new File(config, "Incoming");
            File temp = new File(config, "Temp");
            if (!config.mkdirs() && !config.isDirectory()) throw new IOException("Cannot create aMule data folder");
            downloads.mkdirs();
            temp.mkdirs();
            // Wi-Fi filters multicast packets unless the app holds this lock;
            // pupnp uses multicast SSDP discovery to find the UPnP gateway.
            // Hold it only when the saved aMule configuration enables UPnP.
            if (isUpnpEnabled(config) && multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
            android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean remote = prefs.getBoolean(REMOTE_ENABLED, false);
            if (!remote) writeAllowedRemoteDirectories(config);
            String ecPassword;
            String ecHost;
            int ecPort;
            if (remote) {
                ecHost = prefs.getString(REMOTE_HOST, "").trim();
                ecPort = prefs.getInt(REMOTE_PORT, 4712);
                if (ecHost.isEmpty() || ecHost.contains("\n") || ecHost.contains("\r")) {
                    throw new IOException("Enter a valid remote aMule host");
                }
                ecPassword = RemoteCredentialStore.read(this);
                if (ecPassword.isEmpty()) throw new IOException("Enter the remote EC password");
            } else {
                ecHost = "127.0.0.1";
                ecPort = 4712;
                ecPassword = prefs.getString(EC_PASSWORD, null);
                if (ecPassword == null || ecPassword.isEmpty()) ecPassword = randomSecret();
            }
            String adminPassword = prefs.getString(ADMIN_PASSWORD, null);
            if (adminPassword == null || adminPassword.isEmpty()) adminPassword = randomSecret();
            android.content.SharedPreferences.Editor credentialEdit = prefs.edit()
                    .putString(ADMIN_PASSWORD, adminPassword);
            if (!remote) credentialEdit.putString(EC_PASSWORD, ecPassword);
            if (!credentialEdit.commit()) {
                throw new IOException("Could not save the aMule login credentials");
            }
            writePrivateFile(new File(config, "amuleapi.conf"),
                    "[Server]\nBindAddress=127.0.0.1\nPort=4713\n"
                            + "[EC]\nHost=" + ecHost + "\nPort=" + ecPort + "\nPassword=" + ecPassword
                            + "\nEncryption=1\n");

            File nativeDir = new File(getApplicationInfo().nativeLibraryDir);
            File daemonBinary = new File(nativeDir, "libamuled.so");
            File apiBinary = new File(nativeDir, "libamuleapi.so");
            if (!daemonBinary.canExecute() || !apiBinary.canExecute()) {
                throw new IOException("aMule binaries are missing or not executable");
            }

            File daemonLog = new File(config, "amuled.log");
            if (!remote) {
                ProcessBuilder daemonBuilder = new ProcessBuilder(
                        daemonBinary.getAbsolutePath(), "--config-dir", config.getAbsolutePath(),
                        "--ec-config", "--enable-stdin", "--log-stdout");
                daemonBuilder.redirectErrorStream(true).redirectOutput(daemonLog);
                if (stopRequested) return;
                daemon = startDaemon(daemonBuilder, ecPassword);
                String stale = staleDaemonReason(daemon, daemonLog);
                if (stale != null) {
                    // A process killed before it could stop its children (an in-place update,
                    // or a launch with no activity behind it) still owns the instance lock and
                    // the control port. The new daemon exits at once and the API would attach
                    // to the stale one, so replace both.
                    android.util.Log.w(TAG, "Replacing the daemon: " + stale);
                    stopProcess(daemon);
                    daemon = null;
                    stopAbandonedChildren(daemonBinary, new File(config, "muleLock"));
                    daemon = startDaemon(daemonBuilder, ecPassword);
                }
                if (!waitForPort(4712, 30000)) throw new IOException("aMule daemon did not open its control port");
            }

            ProcessBuilder setAdmin = new ProcessBuilder(apiBinary.getAbsolutePath(),
                    "--config-dir", config.getAbsolutePath(), "--set-admin-pass=" + adminPassword);
            setAdmin.redirectErrorStream(true).redirectOutput(new File(config, "api-setup.log"));
            Process setup = setAdmin.start();
            if (!setup.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || setup.exitValue() != 0) {
                throw new IOException("Could not initialise the aMule web login");
            }

            reapAbandonedApi(apiBinary);
            startWebApiWithRetry(apiBinary, config, !remote);

            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(ADMIN_PASSWORD, adminPassword).putBoolean(READY, true)
                    .putString(LAST_ERROR, "").apply();
            if (!remote) startDownloadExporter(downloads);
            coreReady = true;
            resetRecoveryBackoff();
            checkStorageSafely();
            updateNetworkNotification();
        } catch (Exception error) {
            // A partial startup must not leave the daemon running without its web interface.
            stopProcess(api);
            stopProcess(daemon);
            api = null;
            daemon = null;
            coreReady = false;
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
            if (!stopRequested) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(READY, false).putString(LAST_ERROR, error.getMessage()).apply();
                updateNotification("aMule could not start: " + error.getMessage());
                recordRecoveryFailure();
            }
        } finally {
            starting = false;
        }
    }

    private void startWebApiWithRetry(File apiBinary, File config, boolean requireDaemon) throws Exception {
        // Remote EC connection failures should reach the UI promptly. A working remote
        // connection can take several retries to settle, so retain a short grace period;
        // standalone startup keeps its longer daemon startup window.
        boolean remote = !requireDaemon;
        long deadline = System.currentTimeMillis() + (remote ? 30_000 : 90_000);
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            if (stopRequested) throw new IOException("aMule startup was stopped");
            if (requireDaemon && (daemon == null || !daemon.isAlive())) {
                throw new IOException("aMule daemon stopped before its web interface was ready");
            }

            attempt++;
            ProcessBuilder apiBuilder = new ProcessBuilder(apiBinary.getAbsolutePath(),
                    "--config-dir", config.getAbsolutePath(), "--foreground");
            apiBuilder.redirectErrorStream(true).redirectOutput(new File(config, "amuleapi.log"));
            api = apiBuilder.start();
            if (stopRequested) {
                stopProcess(api);
                api = null;
                throw new IOException("aMule startup was stopped");
            }

            long attemptTimeout = Math.min(30_000, deadline - System.currentTimeMillis());
            if (waitForPort(4713, attemptTimeout)) {
                android.util.Log.i(TAG, "aMule web interface ready on attempt " + attempt);
                return;
            }

            android.util.Log.w(TAG, "aMule web interface did not connect to the daemon on attempt " + attempt);
            stopProcess(api);
            api = null;
            if (requireDaemon && (daemon == null || !daemon.isAlive())) {
                throw new IOException("aMule daemon stopped before its web interface was ready");
            }
            Thread.sleep(1000);
        }

        if (remote) {
            android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            String host = prefs.getString(REMOTE_HOST, "").trim();
            int port = prefs.getInt(REMOTE_PORT, 4712);
            throw new IOException("Could not connect to the remote aMule core at " + host + ":" + port
                    + " within 30 seconds. Check the remote host and EC port, confirm EC is enabled and the password is correct, then retry.");
        }
        throw new IOException("aMule web interface did not start after retrying the daemon control connection");
    }

    private boolean waitForPort(int port, long timeoutMs) throws InterruptedException {
        long until = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < until) {
            if (daemon != null && !daemon.isAlive()) return false;
            if (port == 4713 && api != null && !api.isAlive()) return false;
            try (Socket socket = new Socket("127.0.0.1", port)) {
                return true;
            } catch (IOException ignored) {
                Thread.sleep(300);
            }
        }
        return false;
    }

    private synchronized void startHealthMonitor() {
        if (healthMonitor != null && !healthMonitor.isShutdown()) return;
        healthMonitor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "aMule-health-monitor");
            thread.setDaemon(true);
            return thread;
        });
        healthMonitor.scheduleWithFixedDelay(this::checkCoreHealthSafely,
                HEALTH_CHECK_SECONDS, HEALTH_CHECK_SECONDS, TimeUnit.SECONDS);
        healthMonitor.scheduleWithFixedDelay(this::checkStorageSafely,
                STORAGE_CHECK_SECONDS, STORAGE_CHECK_SECONDS, TimeUnit.SECONDS);
    }

    private void checkCoreHealthSafely() {
        try {
            checkCoreHealth();
        } catch (RuntimeException error) {
            android.util.Log.e(TAG, "Could not check aMule process health", error);
        }
    }

    private void checkCoreHealth() {
        if (stopRequested || starting || recoveringApi) return;

        boolean remote = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(REMOTE_ENABLED, false);
        Process currentDaemon = daemon;
        if (!remote && (currentDaemon == null || !currentDaemon.isAlive())) {
            if (System.currentTimeMillis() >= nextRecoveryAtMillis) restartCoreAfterFailure();
            return;
        }

        Process currentApi = api;
        if (coreReady && currentApi != null && currentApi.isAlive() && isPortOpen(4713)) {
            apiUnhealthyChecks = 0;
            return;
        }

        if (++apiUnhealthyChecks >= API_FAILURE_THRESHOLD
                && System.currentTimeMillis() >= nextRecoveryAtMillis) {
            restartWebApiAfterFailure();
        }
    }

    private synchronized void restartCoreAfterFailure() {
        if (stopRequested || starting || recoveringApi
                || System.currentTimeMillis() < nextRecoveryAtMillis) return;

        android.util.Log.w(TAG, "aMule daemon stopped unexpectedly; restarting the core");
        coreReady = false;
        starting = true;
        apiUnhealthyChecks = 0;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(READY, false).apply();
        updateNotification("aMule stopped · restarting");
        stopDownloadExporter();
        stopProcess(api);
        stopProcess(daemon);
        api = null;
        daemon = null;
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        new Thread(this::startCore, "aMule-core-recovery").start();
    }

    private synchronized void restartWebApiAfterFailure() {
        if (stopRequested || starting || recoveringApi
                || System.currentTimeMillis() < nextRecoveryAtMillis) return;

        android.util.Log.w(TAG, "aMule web interface stopped responding; restarting its API process");
        apiUnhealthyChecks = 0;
        recoveringApi = true;
        coreReady = false;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(READY, false).apply();
        updateNotification("aMule web interface disconnected · reconnecting");
        new Thread(this::recoverWebApi, "aMule-api-recovery").start();
    }

    private void recoverWebApi() {
        try {
            if (stopRequested) return;
            File config = new File(getFilesDir(), "amule");
            File apiBinary = new File(getApplicationInfo().nativeLibraryDir, "libamuleapi.so");
            boolean remote = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(REMOTE_ENABLED, false);
            if (!remote && (daemon == null || !daemon.isAlive())) {
                throw new IOException("aMule daemon stopped during web interface recovery");
            }
            if (!apiBinary.canExecute()) throw new IOException("aMule web API binary is missing");

            stopProcess(api);
            api = null;
            if (stopRequested) return;
            reapAbandonedApi(apiBinary);
            startWebApiWithRetry(apiBinary, config, !remote);
            if (!remote && (daemon == null || !daemon.isAlive())) {
                throw new IOException("aMule daemon stopped during web interface recovery");
            }

            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(READY, true).putString(LAST_ERROR, "").apply();
            coreReady = true;
            resetRecoveryBackoff();
            updateNetworkNotification();
            android.util.Log.i(TAG, "aMule web interface recovered");
        } catch (Exception error) {
            coreReady = false;
            if (!stopRequested) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(READY, false).putString(LAST_ERROR, error.getMessage()).apply();
                updateNotification("Web interface recovery failed: " + error.getMessage());
                recordRecoveryFailure();
                android.util.Log.e(TAG, "Could not recover the aMule web interface", error);
            }
        } finally {
            recoveringApi = false;
        }
    }

    private boolean isPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private synchronized void recordRecoveryFailure() {
        recoveryFailures++;
        int shift = Math.min(recoveryFailures - 1, 6);
        long delay = Math.min(MAX_RECOVERY_DELAY_MS, BASE_RECOVERY_DELAY_MS << shift);
        nextRecoveryAtMillis = System.currentTimeMillis() + delay;
        android.util.Log.w(TAG, "Will retry aMule recovery in " + (delay / 1000) + " seconds");
    }

    private synchronized void resetRecoveryBackoff() {
        recoveryFailures = 0;
        nextRecoveryAtMillis = 0;
    }

    private void stopCore() {
        stopRequested = true;
        coreReady = false;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(READY, false).apply();
        ScheduledExecutorService monitor = healthMonitor;
        healthMonitor = null;
        if (monitor != null) monitor.shutdownNow();
        stopDownloadExporter();
        stopProcess(api);
        stopProcess(daemon);
        api = null;
        daemon = null;
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private void startDownloadExporter(File incoming) {
        stopDownloadExporter();
        ScheduledExecutorService exporter = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "aMule-download-export");
            thread.setDaemon(true);
            return thread;
        });
        downloadExporter = exporter;
        CompletedDownloadExporter scanner = new CompletedDownloadExporter(this, incoming);
        exporter.scheduleWithFixedDelay(() -> {
            try {
                scanner.scan();
            } catch (RuntimeException error) {
                android.util.Log.e("aMuleExport", "Could not scan completed downloads", error);
            }
        }, 10, 15, TimeUnit.SECONDS);
    }

    private void stopDownloadExporter() {
        ScheduledExecutorService exporter = downloadExporter;
        downloadExporter = null;
        if (exporter != null) exporter.shutdownNow();
    }

    private boolean isUpnpEnabled(File config) throws IOException {
        File preferences = new File(config, "amule.conf");
        if (!preferences.isFile()) return false;
        boolean inEmuleSection = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(preferences), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("[") && line.endsWith("]")) {
                    inEmuleSection = "[eMule]".equals(line);
                } else if (inEmuleSection && line.startsWith("UPnPEnabled=")) {
                    return "1".equals(line.substring("UPnPEnabled=".length()).trim());
                }
            }
        }
        return false;
    }

    /** Null when the started daemon owns the app, or why it clearly does not.
     *
     *  <p>Only a daemon that merely failed to win the lock still runs while owning the port,
     *  which makes a waitForPort() check pass. Two things give it away: it exits at once, or
     *  its stdio is not the log this process just opened (we set only the child end of the
     *  redirect, so a fresh handle reads back as the log; one inherited across an in-place
     *  update names the previous install's path). The comparison resolves both paths first:
     *  /proc reports /data/data, while getFilesDir() returns /data/user/0, and those are the
     *  same directory through a symlink. */
    private String staleDaemonReason(Process started, File log) {
        try {
            Thread.sleep(2500);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (started == null || !started.isAlive()) return "the new daemon exited at once";
        try {
            Process readlink = new ProcessBuilder("readlink", "/proc/" + processId(started) + "/fd/1")
                    .redirectErrorStream(true).start();
            String target;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    readlink.getInputStream(), StandardCharsets.UTF_8))) {
                target = reader.readLine();
            }
            readlink.waitFor(5, TimeUnit.SECONDS);
            if (target == null
                    || !canonicalPath(target.trim()).equals(canonicalPath(log.getAbsolutePath()))) {
                return "it is a leftover holding the instance lock (stdout " + (target == null ? "unreadable" : target.trim()) + ")";
            }
        } catch (IOException | InterruptedException ignored) {
            return null;
        }
        return null;
    }

    private static String canonicalPath(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException ignored) {
            return path;
        }
    }

    /** Process.pid() is API 26, but the app's minimum is 33 and this keeps the call sites
     *  simple; the field has been there since Process was introduced. */
    private static String processId(Process process) {
        if (process == null) return null;
        try {
            java.lang.reflect.Field field = process.getClass().getDeclaredField("pid");
            field.setAccessible(true);
            return String.valueOf(field.getInt(process));
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private Process startDaemon(ProcessBuilder builder, String ecPassword) throws IOException {
        Process started = builder.start();
        started.getOutputStream().write((ecPassword + "\n").getBytes(StandardCharsets.UTF_8));
        started.getOutputStream().close();
        return started;
    }

    /** Runs just before the API starts, for the case where the daemon holds its control port
     *  but a leftover API from an earlier process still holds the web port. */
    private void reapAbandonedApi(File apiBinary) {
        if (api != null || !isPortOpen(4713)) return;
        android.util.Log.w(TAG, "Port 4713 is held without a known API process; stopping the orphan");
        stopAbandonedChildren(apiBinary, null);
    }

    /** Stops a process left behind by an earlier app process.
     *
     *  <p>A process that dies without stopping its children -- an in-place update, or one
     *  killed from outside -- leaves a daemon holding `amuled`'s instance lock and control
     *  port. The next daemon exits at once on the lock and the API talks to the stale core,
     *  so the leftovers have to go before anything is started.
     *
     *  <p>Leftovers from a previous install can run under a path the current app cannot
     *  list (`ps` in the app's SELinux domain only shows its own processes), so the daemon
     *  is found through the pid it records in `muleLock` instead. The API keeps no lock
     *  file, but a leftover API runs in the app's own domain and is visible to `ps`. Both
     *  routes match on the executable name so a recycled pid is not killed by accident.
     *
     *  <p>Under the emulator's binfmt translation the recorded process is the runner and
     *  the binary runs in a worker beneath it; the worker is stopped with its parent, since
     *  the parent would otherwise respawn nothing and keep the ports.
     *
     *  @param lock the file naming the process to stop, or null to use the process list
     *  @return whether anything was stopped */
    private boolean stopAbandonedChildren(File binary, File lock) {
        if (binary == null) return false;
        Map<String, String> children = new HashMap<>();
        List<String> pids = new ArrayList<>();
        for (String[] row : processRows()) {
            if (lock == null && runsBinary(row[2], row[3], binary.getName())) pids.add(row[0]);
            String existing = children.get(row[1]);
            children.put(row[1], existing == null ? row[0] : existing + " " + row[0]);
        }
        if (lock != null) {
            String locked = lockedProcessId(lock, binary);
            if (locked == null) {
                // A lock whose process is gone still refuses the next daemon, so clear it.
                if (recordedPid(lock) != null) lock.delete();
                return false;
            }
            pids.add(locked);
        }
        if (pids.isEmpty()) return false;
        for (String pid : pids) {
            String extra = children.get(pid);
            if (extra != null) pids.addAll(java.util.Arrays.asList(extra.split(" ")));
        }
        String list = String.join(" ", pids);
        android.util.Log.w(TAG, "Stopping abandoned " + binary.getName() + " process(es): " + list);
        try {
            new ProcessBuilder("sh", "-c", "kill -9 " + list).inheritIO().start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException failed) {
            return false;
        }
        // The daemon refuses to start while muleLock names a pid that is gone, unlike the
        // kernel, which frees the port a moment after the process dies.
        if (lock != null && lock.exists() && !pidAlive(pids.get(0))) lock.delete();
        for (int i = 0; i < 25 && (isPortOpen(4712) || isPortOpen(4713)); i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return true;
    }

    /** PID, PPID, first two argv entries for every process the app can see. */
    private static List<String[]> processRows() {
        List<String[]> rows = new ArrayList<>();
        Process ps;
        try {
            ps = new ProcessBuilder("ps", "-A", "-w", "-o", "PID,PPID,ARGS").redirectErrorStream(true).start();
        } catch (IOException failed) {
            return rows;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                ps.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+", 5);
                if (parts.length < 4) continue;
                rows.add(new String[] { parts[0], parts[1], parts[2], parts[3] });
            }
        } catch (IOException ignored) {
            // keep the rows read so far
        }
        return rows;
    }

    private static boolean runsBinary(String runner, String argument, String name) {
        return runner.substring(runner.lastIndexOf('/') + 1).equals(name)
                || argument.substring(argument.lastIndexOf('/') + 1).equals(name);
    }

    private static boolean pidAlive(String pid) {
        return new File("/proc", pid).exists();
    }

    /** The pid in the lock file, once a daemon has written it, or null if it never comes or
     *  belongs to something else. The file can lag the process that writes it. */
    private static String lockedProcessId(File lock, File binary) {
        long waitUntil = System.currentTimeMillis() + 3000;
        while (true) {
            String pid = lockPid(lock, binary);
            if (pid != null) return pid;
            if (System.currentTimeMillis() >= waitUntil) return null;
            try {
                Thread.sleep(150);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private static String recordedPid(File lock) {
        try {
            String pid = new String(java.nio.file.Files.readAllBytes(lock.toPath()),
                    StandardCharsets.UTF_8).split("\n")[0].trim();
            return pid.matches("\\d+") ? pid : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static String lockPid(File lock, File binary) {
        String pid = recordedPid(lock);
        if (pid == null) return null;
        try {
            String stat = new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("/proc", pid, "stat")), StandardCharsets.UTF_8);
            String name = stat.substring(stat.indexOf('(') + 1, stat.lastIndexOf(')'));
            // A locked entry names the daemon, or the binfmt runner on top of it.
            return name.equals(binary.getName()) || name.startsWith("ndk_translation_program_runner") ? pid : null;
        } catch (IOException | SecurityException | IndexOutOfBoundsException ignored) {
            return null;
        }
    }

    private static void stopProcess(Process process) {
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private String randomSecret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder(48);
        for (byte value : bytes) out.append(String.format("%02x", value & 0xff));
        return out.toString();
    }

    private void writePrivateFile(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes("UTF-8"));
            out.getFD().sync();
        }
        if (!file.setReadable(false, false) || !file.setWritable(false, false)
                || !file.setReadable(true, true) || !file.setWritable(true, true)) {
            throw new IOException("Could not restrict permissions on " + file.getName());
        }
    }

    private void writeAllowedRemoteDirectories(File config) throws IOException {
        File allowed = new File(config, "allowed-remote-dirs.dat");
        LinkedHashSet<String> roots = new LinkedHashSet<>();
        if (allowed.isFile()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(allowed), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) roots.add(line);
                }
            }
        }
        roots.add(config.getAbsolutePath());
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (downloads != null) roots.add(downloads.getAbsolutePath());
        StringBuilder text = new StringBuilder();
        for (String root : roots) text.append(root).append('\n');
        writePrivateFile(allowed, text.toString());
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "aMule transfers",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent stop = new Intent(this, MainActivity.class).setAction(ACTION_STOP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent action = PendingIntent.getActivity(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("aMule")
                .setContentText("Starting aMule…")
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", action)
                .build();
    }

    private void updateNotification(String text) {
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, MainActivity.class).setAction(ACTION_STOP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent action = PendingIntent.getActivity(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("aMule").setContentText(text).setContentIntent(content).setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", action).build();
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification);
    }

    private void watchDefaultNetwork() {
        if (connectivityManager == null || networkCallback != null) return;

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                updateNetworkNotification();
            }

            @Override
            public void onLost(Network network) {
                updateNetworkNotification();
            }

            @Override
            public void onUnavailable() {
                updateNetworkNotification();
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                updateNetworkNotification();
            }
        };

        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
            updateNetworkNotification();
        } catch (RuntimeException error) {
            android.util.Log.w(TAG, "Could not monitor network changes", error);
            networkCallback = null;
        }
    }

    private void updateNetworkNotification() {
        if (!coreReady) return;

        Network active = connectivityManager == null ? null : connectivityManager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null || connectivityManager == null
                ? null : connectivityManager.getNetworkCapabilities(active);
        if (capabilities == null) {
            networkStatus = "No network connection";
        } else if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            networkStatus = "Network changing · checking internet";
        } else {
            networkStatus = "Internet available · aMule is running";
        }
        updateRunningNotification();
    }

    private void checkStorageSafely() {
        if (!coreReady) return;
        try {
            long usableBytes = new File(getFilesDir(), "amule").getUsableSpace();
            availableStorageBytes = usableBytes;
            lowStorage = usableBytes < LOW_STORAGE_THRESHOLD_BYTES;
            updateRunningNotification();
        } catch (RuntimeException error) {
            android.util.Log.e(TAG, "Could not check available storage", error);
        }
    }

    private void updateRunningNotification() {
        if (!coreReady) return;
        String status = lowStorage
                ? "Low storage · " + Formatter.formatShortFileSize(this, availableStorageBytes) + " free"
                : networkStatus;
        updateNotification(status);
    }

    @Override
    public void onDestroy() {
        stopCore();
        if (connectivityManager != null && networkCallback != null) {
            connectivityManager.unregisterNetworkCallback(networkCallback);
            networkCallback = null;
        }
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
