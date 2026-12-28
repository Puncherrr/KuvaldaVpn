package com.kuvaldavpn.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.amnezia.awg.backend.GoBackend;
import org.amnezia.awg.backend.Tunnel;
import org.amnezia.awg.config.BadConfigException;
import org.amnezia.awg.config.Config;

import org.json.JSONException;
import org.json.JSONObject;
import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener;
import com.startapp.sdk.adsbase.adlisteners.VideoListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String PREFERENCES_FILE = "vpn_identity";
    private static final String INSTALLATION_ID_KEY = "installation_id";
    private static final String SESSION_EXPIRES_AT_KEY = "session_expires_at";
    private static final String PROFILE_FILE = "vpn-profile.conf";
    private static final String TEMP_PROFILE_FILE = "vpn-profile.conf.tmp";
    private static final int REQUEST_VPN_PERMISSION = 2;
    private static final int MAX_RESPONSE_BYTES = 80 * 1024;
    private static final long SESSION_DURATION_MILLIS = 2 * 60 * 60 * 1000L;
    private static final int COLOR_BACKGROUND = Color.rgb(18, 18, 18);
    private static final int COLOR_SURFACE = Color.rgb(30, 30, 30);
    private static final int COLOR_ACCENT = Color.rgb(0, 188, 212);
    private static final int COLOR_TEXT_PRIMARY = Color.rgb(245, 245, 245);
    private static final int COLOR_TEXT_SECONDARY = Color.rgb(176, 176, 176);
    private static final List<String> SPLIT_TUNNEL_PACKAGES = Arrays.asList(
            "ru.sberbankmobile",
            "com.idamob.tinkoff.android",
            "ru.vtb24.mobilebanking.android",
            "ru.alfabank.mobile.android",
            "ru.gosuslugi.main",
            "ru.ozon.app.android",
            "com.wildberries.ru",
            "ru.yandex.taxi",
            "ru.kinopoisk",
            "ru.vk.android");

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AdManager adManager = new AdManager();
    private static volatile MainActivity activeActivity;
    private static GoBackend backend;
    private static final Tunnel TUNNEL = new Tunnel() {
        @Override
        public String getName() {
            return "kuvalda-vpn";
        }

        @Override
        public void onStateChange(final State newState) {
            final MainActivity activity = activeActivity;
            if (activity != null) {
                activity.runOnUiThread(() -> activity.applyTunnelState(newState));
            }
        }
    };

    private TextView profileText;
    private TextView statusText;
    private Button connectButton;
    private Button extendSessionButton;
    private Button refreshRouteButton;
    private Runnable pendingVpnAction;
    private boolean busy;
    private boolean connected;
    private boolean sessionExpirationDisconnectPending;

    private final Runnable sessionTicker = new Runnable() {
        @Override
        public void run() {
            if (!connected || sessionExpirationDisconnectPending) {
                return;
            }
            final long expiresAt = getSessionExpiration();
            final long remaining = expiresAt - System.currentTimeMillis();
            if (expiresAt <= 0 || remaining <= 0) {
                expireSession();
                return;
            }
            if (!busy) {
                statusText.setText("Подключено • Осталось: " + formatDuration(remaining));
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COLOR_BACKGROUND);
        getWindow().setNavigationBarColor(COLOR_BACKGROUND);
        getWindow().getDecorView().setSystemUiVisibility(0);
        adManager.init(this);
        adManager.preloadAds();
        createLayout();
        renderControls();
        statusText.setText("Отключено");
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivity = this;
        try {
            synchronized (MainActivity.class) {
                connected = backend != null && backend.getState(TUNNEL) == Tunnel.State.UP;
            }
            if (connected) {
                updateSessionCountdown();
            } else {
                handler.removeCallbacks(sessionTicker);
                statusText.setText("Отключено");
            }
        } catch (Exception exception) {
            connected = false;
            handler.removeCallbacks(sessionTicker);
            statusText.setText("Не удалось проверить VPN: " + errorMessage(exception));
        }
        renderControls();
    }

    @Override
    protected void onPause() {
        if (activeActivity == this) {
            activeActivity = null;
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(sessionTicker);
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(final int requestCode, final int resultCode, final Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                final Runnable action = pendingVpnAction;
                pendingVpnAction = null;
                if (action != null) {
                    action.run();
                }
            } else {
                pendingVpnAction = null;
                statusText.setText("Разрешение VPN не предоставлено.");
            }
        }
    }

    private void createLayout() {
        final int padding = dp(24);
        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(padding, padding, padding, padding);
        layout.setBackgroundColor(COLOR_BACKGROUND);

        final TextView title = new TextView(this);
        title.setText("Kuvalda VPN");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setGravity(Gravity.CENTER);
        layout.addView(title, matchWrap());

        final TextView description = new TextView(this);
        description.setText("Подключение по выданному VPN-профилю.");
        description.setTextSize(16);
        description.setTextColor(COLOR_TEXT_SECONDARY);
        description.setGravity(Gravity.CENTER);
        description.setPadding(0, dp(10), 0, dp(24));
        layout.addView(description, matchWrap());

        profileText = new TextView(this);
        profileText.setTextSize(14);
        profileText.setTextColor(COLOR_TEXT_SECONDARY);
        profileText.setGravity(Gravity.CENTER);
        layout.addView(profileText, matchWrap());

        statusText = new TextView(this);
        statusText.setTextSize(18);
        statusText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        statusText.setTextColor(COLOR_ACCENT);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, dp(24), 0, dp(24));
        layout.addView(statusText, matchWrap());

        connectButton = createButton("Подключить");
        connectButton.setTextSize(20);
        connectButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        connectButton.setTextColor(Color.WHITE);
        connectButton.setMinHeight(dp(72));
        connectButton.setElevation(dp(4));
        connectButton.setBackground(roundedBackground(COLOR_ACCENT, 24));
        connectButton.setOnClickListener(view -> {
            if (connected) {
                disconnect();
            } else {
                adManager.showConnectInterstitial(() ->
                        requestVpnPermission(this::connect));
            }
        });
        layout.addView(connectButton, matchWrap());

        extendSessionButton = createButton("Добавить +2 часа (Смотреть видео)");
        extendSessionButton.setOnClickListener(view ->
                adManager.showRewardedVideo(this::extendSession));
        layout.addView(extendSessionButton, matchWrap());

        refreshRouteButton = createButton("Сменить маршрут (Ускорить YouTube)");
        refreshRouteButton.setOnClickListener(view ->
                adManager.showRewardedVideo(() ->
                        requestVpnPermission(this::refreshRoute)));
        layout.addView(refreshRouteButton, matchWrap());

        final ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.addView(layout, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scrollView);
    }

    private Button createButton(final String text) {
        final Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(COLOR_TEXT_PRIMARY);
        button.setTextSize(15);
        button.setBackground(roundedBackground(COLOR_SURFACE, 16));
        button.setPadding(dp(16), dp(10), dp(16), dp(10));
        return button;
    }

    private GradientDrawable roundedBackground(final int color, final int radiusDp) {
        final GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radiusDp));
        return background;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(final int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void requestVpnPermission(final Runnable onPermissionGranted) {
        final Intent permissionIntent = VpnService.prepare(this);
        if (permissionIntent == null) {
            onPermissionGranted.run();
        } else {
            pendingVpnAction = onPermissionGranted;
            startActivityForResult(permissionIntent, REQUEST_VPN_PERMISSION);
        }
    }

    private void connect() {
        setBusy(true, "Получение профиля и подключение...");
        EXECUTOR.execute(() -> {
            try {
                final Config config = getOrFetchProfile();
                getBackend().setState(TUNNEL, Tunnel.State.UP, config);
                ensureSessionActive();
                runOnUiThread(() -> {
                    connected = true;
                    sessionExpirationDisconnectPending = false;
                    setBusy(false, "Подключено");
                    renderControls();
                });
            } catch (Exception exception) {
                runOnUiThread(() -> {
                    connected = false;
                    setBusy(false, "Не удалось подключиться: " + errorMessage(exception));
                    renderControls();
                });
            }
        });
    }

    private Config getOrFetchProfile() throws IOException, JSONException, BadConfigException {
        final File profileFile = profileFile();
        if (profileFile.isFile()) {
            try (InputStream input = new FileInputStream(profileFile)) {
                return parseProfile(readLimited(input));
            }
        }

        return fetchAndSaveProfile(getOrCreateInstallationId());
    }

    private Config fetchAndSaveProfile(final String installationId)
            throws IOException, JSONException, BadConfigException {
        final JSONObject response = requestProfile(installationId, false);
        final String profile = response.getString("profile");
        if (profile.trim().isEmpty()) {
            throw new IOException("VPN API вернул пустой профиль.");
        }
        final Config config = parseProfile(profile.getBytes(StandardCharsets.UTF_8));
        saveProfile(profile);
        return config;
    }

    private String getOrCreateInstallationId() throws IOException {
        final SharedPreferences preferences =
                getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE);
        String installationId = preferences.getString(INSTALLATION_ID_KEY, null);
        if (installationId == null) {
            installationId = UUID.randomUUID().toString();
            if (!preferences.edit().putString(INSTALLATION_ID_KEY, installationId).commit()) {
                throw new IOException("Не удалось сохранить ID установки приложения.");
            }
        }
        return installationId;
    }

    private Config fetchAndSaveProfile(final String installationId, final boolean forceRefresh)
            throws IOException, JSONException, BadConfigException {
        final JSONObject response = requestProfile(installationId, forceRefresh);
        final String profile = response.getString("profile");
        if (profile.trim().isEmpty()) {
            throw new IOException("VPN API вернул пустой профиль.");
        }
        final Config config = parseProfile(profile.getBytes(StandardCharsets.UTF_8));
        saveProfile(profile);
        return config;
    }

    private JSONObject requestProfile(final String installationId,
                                      final boolean forceRefresh)
            throws IOException, JSONException {
        String apiBaseUrl = BuildConfig.VPN_API_BASE_URL.trim();
        while (apiBaseUrl.endsWith("/")) {
            apiBaseUrl = apiBaseUrl.substring(0, apiBaseUrl.length() - 1);
        }
        if (!apiBaseUrl.startsWith("https://")
                || apiBaseUrl.contains("vpn.example.invalid")) {
            throw new IOException("Укажите HTTPS-адрес VPN API при сборке приложения.");
        }

        final HttpURLConnection connection =
                (HttpURLConnection) new URL(apiBaseUrl + "/api/v1/profile").openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(20_000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");

        final JSONObject request = new JSONObject();
        request.put("installationId", installationId);
        request.put("forceRefresh", forceRefresh);
        try {
            try (OutputStream output = connection.getOutputStream()) {
                output.write(request.toString().getBytes(StandardCharsets.UTF_8));
            }
            final int responseCode = connection.getResponseCode();
            final InputStream responseStream = responseCode < 400
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            if (responseStream == null) {
                throw new IOException("VPN API вернул HTTP " + responseCode + ".");
            }
            final String responseText;
            try (InputStream input = responseStream) {
                responseText = new String(readLimited(input), StandardCharsets.UTF_8);
            }
            final JSONObject response = new JSONObject(responseText);
            if (responseCode != HttpURLConnection.HTTP_OK
                    && responseCode != HttpURLConnection.HTTP_CREATED) {
                throw new IOException(response.optString(
                        "error", "VPN API вернул HTTP " + responseCode + "."));
            }
            return response;
        } finally {
            connection.disconnect();
        }
    }

    private Config parseProfile(final byte[] profile) throws IOException, BadConfigException {
        String configText = new String(profile, StandardCharsets.UTF_8);
        final List<String> installedPackages = new ArrayList<>();
        final PackageManager packageManager = getPackageManager();
        for (final String packageName : SPLIT_TUNNEL_PACKAGES) {
            try {
                packageManager.getPackageInfo(packageName, 0);
                installedPackages.add(packageName);
            } catch (PackageManager.NameNotFoundException ignored) {
                // Only exclude apps that are installed on this device.
            }
        }
        if (!installedPackages.isEmpty()) {
            final int interfaceHeader = configText.indexOf("[Interface]");
            if (interfaceHeader >= 0) {
                final int lineEnd = configText.indexOf('\n', interfaceHeader);
                final int insertionPoint = lineEnd >= 0 ? lineEnd + 1 : configText.length();
                final String excludedApplications = String.join(", ", installedPackages);
                configText = configText.substring(0, insertionPoint)
                        + "ExcludedApplications = " + excludedApplications + "\n"
                        + configText.substring(insertionPoint);
            }
        }
        return Config.parse(new ByteArrayInputStream(configText.getBytes(StandardCharsets.UTF_8)));
    }

    private byte[] readLimited(final InputStream input) throws IOException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final byte[] buffer = new byte[4096];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > MAX_RESPONSE_BYTES) {
                throw new IOException("Профиль VPN слишком большой.");
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private void saveProfile(final String profile) throws IOException {
        final File temporaryFile = new File(getFilesDir(), TEMP_PROFILE_FILE);
        final File destination = profileFile();
        try {
            try (FileOutputStream output = new FileOutputStream(temporaryFile)) {
                output.write(profile.getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            try {
                Files.move(temporaryFile.toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporaryFile.toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile.toPath());
        }
    }

    private File profileFile() {
        return new File(getFilesDir(), PROFILE_FILE);
    }

    private void refreshRoute() {
        setBusy(true, "Смена сервера и обновление маршрута...");
        EXECUTOR.execute(() -> {
            try {
                final GoBackend currentBackend = getBackend();
                if (currentBackend.getState(TUNNEL) == Tunnel.State.UP) {
                    currentBackend.setState(TUNNEL, Tunnel.State.DOWN, null);
                }
                Files.deleteIfExists(profileFile().toPath());
                Files.deleteIfExists(new File(getFilesDir(), TEMP_PROFILE_FILE).toPath());

                final String installationId = getOrCreateInstallationId();
                final Config config = fetchAndSaveProfile(installationId, true);
                currentBackend.setState(TUNNEL, Tunnel.State.UP, config);
                ensureSessionActive();
                runOnUiThread(() -> {
                    connected = true;
                    sessionExpirationDisconnectPending = false;
                    setBusy(false, "Подключено");
                    renderControls();
                });
            } catch (Exception exception) {
                final boolean tunnelIsUp;
                try {
                    tunnelIsUp = getBackend().getState(TUNNEL) == Tunnel.State.UP;
                } catch (Exception stateException) {
                    runOnUiThread(() -> {
                        connected = false;
                        setBusy(false, "Не удалось обновить маршрут: "
                                + errorMessage(exception));
                        renderControls();
                    });
                    return;
                }
                runOnUiThread(() -> {
                    connected = tunnelIsUp;
                    setBusy(false, "Не удалось обновить маршрут: "
                            + errorMessage(exception));
                    renderControls();
                });
            }
        });
    }

    private void extendSession() {
        runOnUiThread(() -> {
            if (!connected || busy || sessionExpirationDisconnectPending) {
                return;
            }
            final long expiresAt = getSessionExpiration();
            if (expiresAt <= System.currentTimeMillis()) {
                expireSession();
                return;
            }
            getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE)
                    .edit()
                    .putLong(SESSION_EXPIRES_AT_KEY, expiresAt + SESSION_DURATION_MILLIS)
                    .apply();
            updateSessionCountdown();
        });
    }

    private void ensureSessionActive() {
        final SharedPreferences preferences =
                getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE);
        if (preferences.getLong(SESSION_EXPIRES_AT_KEY, 0) <= System.currentTimeMillis()) {
            preferences.edit()
                    .putLong(SESSION_EXPIRES_AT_KEY,
                            System.currentTimeMillis() + SESSION_DURATION_MILLIS)
                    .apply();
        }
    }

    private long getSessionExpiration() {
        return getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE)
                .getLong(SESSION_EXPIRES_AT_KEY, 0);
    }

    private void updateSessionCountdown() {
        handler.removeCallbacks(sessionTicker);
        if (!connected || sessionExpirationDisconnectPending) {
            return;
        }
        sessionTicker.run();
    }

    private void expireSession() {
        getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE)
                .edit()
                .remove(SESSION_EXPIRES_AT_KEY)
                .apply();
        sessionExpirationDisconnectPending = true;
        disconnect();
    }

    private String formatDuration(final long durationMillis) {
        final long totalSeconds = Math.max(0, durationMillis / 1000);
        final long hours = totalSeconds / 3600;
        final long minutes = (totalSeconds % 3600) / 60;
        final long seconds = totalSeconds % 60;
        return String.format(Locale.getDefault(), "%02d:%02d:%02d",
                hours, minutes, seconds);
    }

    private void disconnect() {
        setBusy(true, "Отключение...");
        EXECUTOR.execute(() -> {
            try {
                getBackend().setState(TUNNEL, Tunnel.State.DOWN, null);
                runOnUiThread(() -> {
                    connected = false;
                    sessionExpirationDisconnectPending = false;
                    setBusy(false, "Отключено");
                    renderControls();
                });
            } catch (Exception exception) {
                runOnUiThread(() -> setBusy(false,
                        "Не удалось отключить VPN: " + errorMessage(exception)));
            }
        });
    }

    private GoBackend getBackend() {
        synchronized (MainActivity.class) {
            if (backend == null) {
                backend = new GoBackend(getApplicationContext());
            }
            return backend;
        }
    }

    private void applyTunnelState(final Tunnel.State state) {
        connected = state == Tunnel.State.UP;
        if (!connected) {
            handler.removeCallbacks(sessionTicker);
            sessionExpirationDisconnectPending = false;
        }
        if (!busy) {
            if (connected) {
                updateSessionCountdown();
            } else {
                statusText.setText("Отключено");
            }
        }
        renderControls();
    }

    private void setBusy(final boolean isBusy, final String status) {
        busy = isBusy;
        if (busy) {
            handler.removeCallbacks(sessionTicker);
        }
        statusText.setText(status);
        renderControls();
        if (!busy && connected) {
            updateSessionCountdown();
        }
    }

    private void renderControls() {
        if (profileText == null) {
            return;
        }
        profileText.setText(profileFile().isFile()
                ? "VPN-профиль сохранён на устройстве."
                : "Профиль будет получен от API при первом подключении.");
        connectButton.setText(connected ? "Отключить" : "Подключить");
        connectButton.setEnabled(!busy);
        connectButton.setAlpha(busy ? 0.6f : 1.0f);
        extendSessionButton.setEnabled(
                !busy && connected && !sessionExpirationDisconnectPending);
        refreshRouteButton.setEnabled(!busy);
    }

    private String errorMessage(final Exception exception) {
        final String message = exception.getMessage();
        return message == null || message.trim().isEmpty()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private final class AdManager {
        private Activity activity;
        private StartAppAd connectAd;
        private StartAppAd rewardedAd;
        private boolean completeDelivered;
        private boolean connectWaitPending;

        private void init(final Activity activity) {
            this.activity = activity;
            StartAppSDK.init(activity, "211277514", false);
            StartAppSDK.setTestAdsEnabled(BuildConfig.DEBUG);
            StartAppAd.disableSplash();
        }

        private void preloadAds() {
            if (activity == null || connected) {
                return;
            }
            try {
                connectAd = new StartAppAd(activity);
                rewardedAd = new StartAppAd(activity);
                connectAd.loadAd(StartAppAd.AdMode.AUTOMATIC);
                rewardedAd.loadAd(StartAppAd.AdMode.REWARDED_VIDEO);
            } catch (Exception exception) {
                Toast.makeText(activity, "Не удалось предварительно загрузить рекламу.",
                        Toast.LENGTH_SHORT).show();
            }
        }

        private void showConnectInterstitial(final Runnable onComplete) {
            if (connectWaitPending) {
                return;
            }
            if (connectAd != null && connectAd.isReady()) {
                showReadyConnectAd(onComplete);
                return;
            }
            if (BuildConfig.DEBUG && activity != null) {
                connectWaitPending = true;
                statusText.setText("Загружается тестовая реклама...");
                handler.postDelayed(() -> {
                    connectWaitPending = false;
                    if (connectAd != null && connectAd.isReady()) {
                        showReadyConnectAd(onComplete);
                    } else {
                        statusText.setText("Реклама не загрузилась; продолжаем подключение...");
                        onComplete.run();
                        preloadAds();
                    }
                }, 2000);
                return;
            }
            onComplete.run();
            preloadAds();
        }

        private void showReadyConnectAd(final Runnable onComplete) {
            completeDelivered = false;
            final boolean displayed = connectAd.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad ad) {
                    completeOnce(onComplete);
                    preloadAds();
                }

                @Override
                public void adDisplayed(final Ad ad) {
                }

                @Override
                public void adClicked(final Ad ad) {
                }

                @Override
                public void adNotDisplayed(final Ad ad) {
                    completeOnce(onComplete);
                    preloadAds();
                }
            });
            if (!displayed) {
                completeOnce(onComplete);
                preloadAds();
            }
        }

        private void showRewardedVideo(final Runnable onReward) {
            if (rewardedAd == null || !rewardedAd.isReady()) {
                onReward.run();
                preloadAds();
                return;
            }

            rewardedAd.setVideoListener(new VideoListener() {
                @Override
                public void onVideoCompleted() {
                    onReward.run();
                    if (activity != null) {
                        activity.runOnUiThread(() -> preloadAds());
                    }
                }
            });
            rewardedAd.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad ad) {
                    preloadAds();
                }

                @Override
                public void adDisplayed(final Ad ad) {
                }

                @Override
                public void adClicked(final Ad ad) {
                }

                @Override
                public void adNotDisplayed(final Ad ad) {
                    preloadAds();
                }
            });
        }

        private void completeOnce(final Runnable onComplete) {
            if (!completeDelivered) {
                completeDelivered = true;
                onComplete.run();
            }
        }
    }
}
