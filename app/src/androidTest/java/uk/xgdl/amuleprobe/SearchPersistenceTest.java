package uk.xgdl.amuleprobe;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression check for the Android SearchList store.
 *
 * <p>Android can restart the daemon after the UI closes a search. Before the fix, closing a
 * search only marked the stored-search set dirty and relied on the core timer, so a restart
 * within the flush interval reloaded StoredSearches.met and resurrected the closed tab. The
 * daemon now writes the file as part of closing. This test drives the real API, so it fails
 * if that write regresses.
 */
@RunWith(AndroidJUnit4.class)
public final class SearchPersistenceTest {
    private static final String PREFS = "amule_runtime";
    private static final String BASE = "http://127.0.0.1:4713/api/v1";
    private static final String ADMIN_PASSWORD = "admin_password";
    private static final long CORE_TIMEOUT_MS = 120000;

    private Context target;
    private String query;
    private long searchId = -1;
    private String token;

    @Before
    public void setUp() throws Exception {
        target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        startService();
        assertTrue("Daemon and API did not become ready", waitForCore());
        login();
        connectKad();
        // A unique query keeps the assertions independent of searches left by other tests.
        query = "codexpersist" + Long.toHexString(System.nanoTime());
    }

    @After
    public void cleanUp() throws Exception {
        if (searchId > 0 && hasSearch(searchId)) {
            request("DELETE", "/search/" + searchId, null);
        }
        if (token != null) {
            try {
                request("POST", "/auth/logout", null);
            } catch (AssertionError ignored) {
                // the daemon may already be gone
            }
        }
    }

    @Test
    public void closedSearchStaysClosedAfterDaemonRestart() throws Exception {
        String body = new JSONObject().put("query", query).put("type", "kad").toString();
        HttpURLConnection started = request("POST", "/search", body);
        assertEquals(202, started.getResponseCode());
        searchId = new JSONObject(read(started)).getLong("search_id");
        assertTrue("Search " + query + " was not listed after starting", hasSearch(searchId));

        // Give the core's dirty-flush tick a chance to store the search while it is open,
        // so the close has a stored record to remove instead of racing an empty file.
        assertTrue("The open search was never written to StoredSearches.met",
                waitForStored(true));

        HttpURLConnection closed = request("DELETE", "/search/" + searchId, null);
        assertEquals(204, closed.getResponseCode());

        // A missing file would match "not stored" for the wrong reason, so require it here.
        assertTrue("StoredSearches.met is missing after the close",
                storedSearchesFile().isFile());
        assertFalse("Closed search survived in StoredSearches.met", storedIndexOf(query) >= 0);

        restartDaemon();
        login();
        connectKad();
        assertFalse("Closed search was resurrected after a restart", hasSearch(searchId));
    }

    /** Kad searches need a working network. Local nodes are enough, so no server is required. */
    private void connectKad() throws Exception {
        long deadline = System.currentTimeMillis() + 60000;
        while (System.currentTimeMillis() < deadline) {
            HttpURLConnection status = request("GET", "/status", null);
            JSONObject kad = new JSONObject(read(status)).optJSONObject("kad");
            String state = kad == null ? "" : kad.optString("state");
            if (state.equals("connected")) {
                return;
            }
            if (!state.equals("connecting")) {
                request("POST", "/networks/connect",
                        new JSONObject().put("network", "kad").toString());
            }
            TimeUnit.SECONDS.sleep(2);
        }
        throw new AssertionError("Kad did not connect");
    }

    private void login() throws Exception {
        String password = target.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(ADMIN_PASSWORD, null);
        assertNotNull("The app did not store an API admin password", password);
        String body = new JSONObject().put("password", password).toString();
        long deadline = System.currentTimeMillis() + 60000;
        AssertionError last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpURLConnection connection = request("POST", "/auth/login", body, "application/jwt");
                token = new JSONObject(read(connection)).getString("token");
                assertFalse("Login did not return a token", token.isEmpty());
                return;
            } catch (AssertionError failure) {
                last = failure;
                TimeUnit.SECONDS.sleep(2);
            }
        }
        throw new AssertionError("API login kept failing", last);
    }

    /** Instrumentation replaces the app process, so the foreground service that owns the
     *  daemon is not running when the test starts and has to be brought up again. */
    private void startService() {
        Intent intent = new Intent(target, AmuleService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            target.startForegroundService(intent);
        } else {
            target.startService(intent);
        }
    }

    private boolean hasSearch(long id) throws Exception {
        HttpURLConnection connection = request("GET", "/search?page_size=200", null);
        assertEquals(200, connection.getResponseCode());
        JSONArray searches = new JSONObject(read(connection)).getJSONArray("searches");
        for (int i = 0; i < searches.length(); i++) {
            if (searches.getJSONObject(i).getLong("search_id") == id) {
                return true;
            }
        }
        return false;
    }

    /** Index of the query inside StoredSearches.met, or -1. The file stores strings as
     *  UTF-16LE, so it is scanned as such rather than through assumed encoding. */
    private int storedIndexOf(String needle) throws Exception {
        // A fresh install has no file until the first store, so absence means "not stored".
        if (!storedSearchesFile().isFile()) {
            return -1;
        }
        byte[] raw = java.nio.file.Files.readAllBytes(storedSearchesFile().toPath());
        String text = new String(raw, StandardCharsets.UTF_16LE);
        int first = text.indexOf(needle);
        if (first >= 0) {
            return first;
        }
        return new String(raw, StandardCharsets.ISO_8859_1).indexOf(needle);
    }

    /** The core only writes the file on its 30-second dirty-flush tick, so an open search has
     *  to reach the stored set before the close can be shown to remove it. */
    private boolean waitForStored(boolean expected) throws Exception {
        long deadline = System.currentTimeMillis() + 90000;
        while (System.currentTimeMillis() < deadline) {
            if ((storedIndexOf(query) >= 0) == expected) {
                return true;
            }
            TimeUnit.SECONDS.sleep(2);
        }
        return false;
    }

    private File storedSearchesFile() {
        return new File(target.getFilesDir(), "amule/StoredSearches.met");
    }

    private void restartDaemon() throws Exception {
        String previousPid = daemonPid();
        assertNotNull("aMule daemon was not running before the restart", previousPid);
        SharedPreferences prefs = target.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putBoolean("ready", false).commit();
        Process kill = runProcess("sh", "-c", "pkill -9 -f libamuled\\.so");
        assertTrue("pkill did not finish", kill.waitFor(10, TimeUnit.SECONDS));
        // pkill matches its own `sh -c` command line, which SIGKILL also terminates (137).
        int status = kill.exitValue();
        assertTrue("pkill could not find the daemon (exit " + status + ")",
                status == 0 || status == 137);

        long deadline = System.currentTimeMillis() + CORE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline && previousPid.equals(daemonPid())) {
            TimeUnit.SECONDS.sleep(1);
        }
        assertFalse("the daemon did not restart", previousPid.equals(daemonPid()));
        assertTrue("Daemon and API did not become ready after restart", waitForCore());
    }

    private String daemonPid() throws Exception {
        Process process = runProcess("sh", "-c", "ps -A -o PID,ARGS");
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("libamuled.so")) {
                    return line.trim().split("\\s+")[0];
                }
            }
        } finally {
            process.waitFor(10, TimeUnit.SECONDS);
        }
        return null;
    }

    private Process runProcess(String... command) throws Exception {
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    /** The API is authenticated, so readiness means a TCP accept on its port once the service
     *  reports itself ready; that flag only becomes true after the API has started listening. */
    private boolean waitForCore() throws InterruptedException {
        long deadline = System.currentTimeMillis() + CORE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            SharedPreferences prefs = target.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (prefs.getBoolean("ready", false) && apiListening()) {
                return true;
            }
            TimeUnit.SECONDS.sleep(2);
        }
        return false;
    }

    private boolean apiListening() {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", 4713), 500);
            return true;
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    private HttpURLConnection request(String method, String path, String jsonBody) throws Exception {
        return request(method, path, jsonBody, null);
    }

    private HttpURLConnection request(String method, String path, String jsonBody, String accept)
            throws Exception {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(BASE + path).openConnection();
        connection.setRequestMethod(method);
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        if (accept != null) connection.setRequestProperty("Accept", accept);
        if (jsonBody != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.getOutputStream().write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = connection.getResponseCode();
        if (code / 100 != 2) {
            throw new AssertionError(method + " " + path + " -> " + code + ": " + read(connection));
        }
        return connection;
    }

    private String read(HttpURLConnection connection) throws Exception {
        InputStream stream = connection.getResponseCode() / 100 == 2
                ? connection.getInputStream() : connection.getErrorStream();
        if (stream == null) {
            return "";
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) >= 0) {
                out.write(buffer, 0, count);
            }
            return out.toString("UTF-8");
        }
    }
}
