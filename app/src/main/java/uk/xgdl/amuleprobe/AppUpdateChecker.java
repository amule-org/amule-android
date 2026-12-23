package uk.xgdl.amuleprobe;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Looks for a newer app release on GitHub.
 *
 * <p>The local API client only speaks to the loopback daemon, whose update check reports
 * the aMule core. The core version ships inside the APK, so it can never be updated on its
 * own; an update that users can act on is an app update.
 */
final class AppUpdateChecker {
    private static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/amule-org/amule-android/releases/latest";

    static final class Result {
        final String latestVersion;
        /** Release page for the newer version, or null when the release has none. */
        final String releaseUrl;

        Result(String latestVersion, String releaseUrl) {
            this.latestVersion = latestVersion;
            this.releaseUrl = releaseUrl;
        }
    }

    private AppUpdateChecker() { }

    /**
     * Returns the newest release, or null when this build is current.
     *
     * @param currentVersion the running versionName, e.g. "0.1.11"
     */
    static Result findNewer(String currentVersion) throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(LATEST_RELEASE_URL).openConnection();
        try {
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "aMule-for-Android");
            int status = connection.getResponseCode();
            if (status == 404) return null;
            if (status == 403 || status == 429) {
                throw new IOException("GitHub rate limited the check (HTTP " + status + "); try again later");
            }
            if (status != 200) throw new IOException("GitHub returned HTTP " + status);
            InputStream stream = connection.getInputStream();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = stream) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) body.write(buffer, 0, count);
            }
            JSONObject release = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null;
            String tag = release.optString("tag_name", "");
            String version = tag.startsWith("v") ? tag.substring(1) : tag;
            if (version.isEmpty() || compare(version, currentVersion) <= 0) return null;
            return new Result(version, release.optString("html_url", null));
        } catch (org.json.JSONException error) {
            throw new IOException("GitHub sent an unreadable release", error);
        } finally {
            connection.disconnect();
        }
    }

    /** Numeric comparison, so 0.1.10 sorts below 0.1.9 instead of above it as text would. */
    static int compare(String left, String right) {
        List<Integer> a = numbers(left), b = numbers(right);
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            int one = i < a.size() ? a.get(i) : 0;
            int two = i < b.size() ? b.get(i) : 0;
            if (one != two) return Integer.compare(one, two);
        }
        return 0;
    }

    /** Numeric components of a version tag; "-preview" on the end is ignored. */
    private static List<Integer> numbers(String version) {
        List<Integer> parts = new ArrayList<>();
        for (String chunk : version.split("[.\\-+]")) {
            int end = 0;
            while (end < chunk.length() && Character.isDigit(chunk.charAt(end))) end++;
            if (end == 0) break;
            try {
                parts.add(Integer.parseInt(chunk.substring(0, end)));
            } catch (NumberFormatException overflow) {
                parts.add(Integer.MAX_VALUE);
            }
        }
        return parts;
    }
}
