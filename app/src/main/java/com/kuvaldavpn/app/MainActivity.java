package com.kuvaldavpn.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.amnezia.awg.backend.GoBackend;
import org.amnezia.awg.backend.Tunnel;
import org.amnezia.awg.config.BadConfigException;
import org.amnezia.awg.config.Config;

import org.json.JSONException;
import org.json.JSONObject;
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
    private static final String PROFILE_CACHE_VERSION_KEY = "profile_cache_version";
    private static final String SESSION_EXPIRES_AT_KEY = "session_expires_at";
    private static final String PROFILE_FILE = "vpn-profile.conf";
    private static final String TEMP_PROFILE_FILE = "vpn-profile.conf.tmp";
    private static final int PROFILE_CACHE_VERSION = 2;
    private static final int REQUEST_VPN_PERMISSION = 2;
    private static final int REQUEST_ROUTE_VPN_PERMISSION = 3;
    private static final int MAX_RESPONSE_BYTES = 80 * 1024;
    private static final long SESSION_DURATION_MILLIS = 2 * 60 * 60 * 1000L;
    private static final int COLOR_BACKGROUND = Color.rgb(13, 16, 21);
    private static final int COLOR_SURFACE = Color.rgb(30, 38, 48);
    private static final int COLOR_TEXT_PRIMARY = Color.rgb(245, 245, 245);
    private static final int COLOR_TEXT_SECONDARY = Color.rgb(166, 177, 190);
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
    private TextView timerText;
    private TextView orbLabel;
    private TextView toggleKnob;
    private TextView adStatusText;
    private FrameLayout toggleTrackView;
    private FrameLayout connectOrb;
    private Button extendSessionButton;
    private Button refreshRouteButton;
    private TransitionDrawable orbTransition;
    private Runnable pendingVpnAction;
    private boolean busy;
    private boolean connected;
    private boolean orbVisualizedConnected;
    private boolean sessionExpirationDisconnectPending;
    private boolean connectFlowPending;
    private String initializationWarning;
    private boolean uiInitializationFailed;
    private String connectionError;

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
            if (!busy && timerText != null) {
                timerText.setText(formatDuration(remaining));
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getWindow().setStatusBarColor(COLOR_BACKGROUND);
            getWindow().setNavigationBarColor(COLOR_BACKGROUND);
            getWindow().getDecorView().setSystemUiVisibility(0);
            createLayout();

            try {
                if (!adManager.init(this, this::setAdDebugStatus)) {
                    initializationWarning = adManager.getInitializationError();
                }
            } catch (Exception | LinkageError error) {
                initializationWarning = "Реклама недоступна: " + errorMessage(error);
            }

            if (initializationWarning != null) {
                statusText.setText(initializationWarning);
            }
            renderControls();
            if (initializationWarning == null) {
                try {
                    adManager.preloadAds();
                    initializationWarning = adManager.getInitializationError();
                    renderControls();
                } catch (Exception | LinkageError error) {
                    initializationWarning = "Реклама недоступна: " + errorMessage(error);
                    renderControls();
                }
            }
        } catch (Exception | LinkageError error) {
            showStartupError(error);
            uiInitializationFailed = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivity = this;
        if (uiInitializationFailed) {
            return;
        }
        try {
            synchronized (MainActivity.class) {
                connected = backend != null && backend.getState(TUNNEL) == Tunnel.State.UP;
            }
            if (connected) {
                updateSessionCountdown();
                adManager.preloadAds();
            } else {
                handler.removeCallbacks(sessionTicker);
                if (timerText != null) {
                    timerText.setText("--:--:--");
                }
                if (initializationWarning == null) {
                    statusText.setText("ЗАЩИЩЕННОЕ СОЕДИНЕНИЕ ОТКЛЮЧЕНО");
                }
            }
        } catch (Exception exception) {
            connected = false;
            handler.removeCallbacks(sessionTicker);
            if (statusText != null) {
                statusText.setText("Не удалось проверить VPN: " + errorMessage(exception));
            }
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
        adManager.release();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(final int requestCode, final int resultCode, final Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                connectFlowPending = false;
                connect();
            } else {
                connectFlowPending = false;
                statusText.setText("Разрешение VPN не предоставлено.");
                renderControls();
            }
        } else if (requestCode == REQUEST_ROUTE_VPN_PERMISSION) {
            final Runnable action = pendingVpnAction;
            pendingVpnAction = null;
            if (resultCode == RESULT_OK && action != null) {
                action.run();
            } else if (resultCode != RESULT_OK) {
                statusText.setText("Разрешение VPN не предоставлено.");
            }
        }
    }

    private void createLayout() {
        final int padding = dp(20);
        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);
        layout.setPadding(padding, dp(18), padding, padding);
        layout.setBackgroundColor(COLOR_BACKGROUND);

        final TextView title = new TextView(this);
        title.setText("Kuvalda VPN");
        title.setTextSize(25);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setGravity(Gravity.CENTER);
        layout.addView(title, matchWrap());

        final TextView description = new TextView(this);
        description.setText("ЗАЩИЩЕННОЕ СОЕДИНЕНИЕ");
        description.setTextSize(12);
        description.setLetterSpacing(0.12f);
        description.setTextColor(COLOR_TEXT_SECONDARY);
        description.setGravity(Gravity.CENTER);
        description.setPadding(0, dp(6), 0, dp(22));
        layout.addView(description, matchWrap());

        connectOrb = new FrameLayout(this);
        final LinearLayout.LayoutParams orbFrameParams =
                new LinearLayout.LayoutParams(dp(190), dp(190));
        orbFrameParams.gravity = Gravity.CENTER_HORIZONTAL;
        connectOrb.setLayoutParams(orbFrameParams);
        orbTransition = new TransitionDrawable(new Drawable[]{
                createOrbDrawable(false), createOrbDrawable(true)
        });
        orbTransition.setCrossFadeEnabled(true);
        connectOrb.setBackground(orbTransition);
        connectOrb.setElevation(dp(16));
        connectOrb.setClickable(true);
        connectOrb.setFocusable(true);

        final LinearLayout orbContent = new LinearLayout(this);
        orbContent.setOrientation(LinearLayout.VERTICAL);
        orbContent.setGravity(Gravity.CENTER);
        final FrameLayout.LayoutParams orbContentParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        orbContentParams.bottomMargin = dp(18);

        final TextView orbCenter = new TextView(this);
        orbCenter.setText("VPN");
        orbCenter.setTextSize(32);
        orbCenter.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        orbCenter.setTextColor(COLOR_TEXT_PRIMARY);
        orbCenter.setGravity(Gravity.CENTER);
        orbContent.addView(orbCenter, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)));

        orbLabel = new TextView(this);
        orbLabel.setText("НАЖМИТЕ");
        orbLabel.setTextSize(11);
        orbLabel.setLetterSpacing(0.16f);
        orbLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        orbLabel.setTextColor(COLOR_TEXT_SECONDARY);
        orbLabel.setGravity(Gravity.CENTER);
        orbContent.addView(orbLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));

        connectOrb.addView(orbContent, orbContentParams);

        final GradientDrawable toggleTrack = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(11, 14, 18), Color.rgb(38, 45, 54)});
        toggleTrack.setShape(GradientDrawable.RECTANGLE);
        toggleTrack.setCornerRadius(dp(18));
        toggleTrack.setStroke(dp(1), Color.rgb(95, 106, 118));
        toggleTrackView = new FrameLayout(this);
        toggleTrackView.setBackground(toggleTrack);
        final FrameLayout.LayoutParams toggleParams = new FrameLayout.LayoutParams(
                dp(72), dp(32), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        toggleParams.bottomMargin = dp(20);
        connectOrb.addView(toggleTrackView, toggleParams);

        toggleKnob = new TextView(this);
        toggleKnob.setText("●");
        toggleKnob.setTextSize(16);
        toggleKnob.setTextColor(Color.WHITE);
        toggleKnob.setGravity(Gravity.CENTER);
        toggleKnob.setBackground(roundedBackground(Color.rgb(179, 73, 52), 16));
        final FrameLayout.LayoutParams knobParams = new FrameLayout.LayoutParams(
                dp(26), dp(26), Gravity.START | Gravity.CENTER_VERTICAL);
        knobParams.leftMargin = dp(3);
        toggleTrackView.addView(toggleKnob, knobParams);

        connectOrb.setOnClickListener(view -> {
            if (connected) {
                disconnect();
            } else {
                beginConnectFlow();
            }
        });
        layout.addView(connectOrb);

        timerText = new TextView(this);
        timerText.setText("--:--:--");
        timerText.setTextSize(38);
        timerText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerText.setTextColor(COLOR_TEXT_PRIMARY);
        timerText.setGravity(Gravity.CENTER);
        timerText.setPadding(0, dp(18), 0, dp(2));
        layout.addView(timerText, matchWrap());

        profileText = new TextView(this);
        profileText.setTextSize(12);
        profileText.setTextColor(COLOR_TEXT_SECONDARY);
        profileText.setGravity(Gravity.CENTER);
        profileText.setPadding(0, dp(3), 0, dp(8));
        layout.addView(profileText, matchWrap());

        statusText = new TextView(this);
        statusText.setText("ЗАЩИЩЕННОЕ СОЕДИНЕНИЕ ОТКЛЮЧЕНО");
        statusText.setTextSize(11);
        statusText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        statusText.setLetterSpacing(0.08f);
        statusText.setTextColor(Color.rgb(235, 113, 63));
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, dp(4), 0, dp(20));
        layout.addView(statusText, matchWrap());

        extendSessionButton = createBottomButton("⚡ +2 ЧАСА БЕСПЛАТНО (ВИДЕО)",
                new int[]{Color.rgb(197, 149, 51), Color.rgb(113, 76, 20)},
                Color.rgb(70, 46, 16));
        extendSessionButton.setOnClickListener(view ->
                adManager.showRewardedAd(this::extendSession));
        layout.addView(extendSessionButton, bottomButtonParams());

        refreshRouteButton = createBottomButton("🚀 СМЕНИТЬ МАРШРУТ (УСКОРИТЬ)",
                new int[]{Color.rgb(71, 126, 177), Color.rgb(34, 65, 98)},
                Color.rgb(21, 39, 57));
        refreshRouteButton.setOnClickListener(view ->
                adManager.showRewardedAd(() ->
                        requestVpnPermission(this::refreshRoute)));
        layout.addView(refreshRouteButton, bottomButtonParams());

        adStatusText = new TextView(this);
        adStatusText.setTextSize(10);
        adStatusText.setTextColor(COLOR_TEXT_SECONDARY);
        adStatusText.setGravity(Gravity.CENTER);
        adStatusText.setPadding(0, dp(8), 0, dp(4));
        adStatusText.setVisibility(BuildConfig.DEBUG ? View.VISIBLE : View.GONE);
        layout.addView(adStatusText, matchWrap());

        final ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.addView(layout, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scrollView);
    }

    private LayerDrawable createOrbDrawable(final boolean isConnected) {
        final int[] faceColors = isConnected
                ? new int[]{Color.rgb(0, 230, 118), Color.rgb(0, 161, 82)}
                : new int[]{Color.rgb(53, 65, 78), Color.rgb(22, 28, 36)};
        final int rimColor = isConnected
                ? Color.rgb(83, 255, 169) : Color.rgb(255, 102, 54);
        final GradientDrawable shadow = ovalDrawable(
                new int[]{Color.rgb(4, 6, 9), Color.rgb(9, 12, 16)},
                Color.BLACK, dp(2));
        final GradientDrawable rim = ovalDrawable(
                new int[]{isConnected ? Color.rgb(33, 219, 123) : Color.rgb(125, 59, 43),
                        isConnected ? Color.rgb(0, 102, 54) : Color.rgb(36, 36, 40)},
                rimColor, dp(2));
        final GradientDrawable face = ovalDrawable(faceColors,
                isConnected ? Color.rgb(135, 255, 194) : Color.rgb(104, 119, 134), dp(1));
        final LayerDrawable layers = new LayerDrawable(new Drawable[]{shadow, rim, face});
        layers.setLayerInset(1, dp(2), dp(2), dp(2), dp(8));
        layers.setLayerInset(2, dp(7), dp(7), dp(7), dp(13));
        return layers;
    }

    private GradientDrawable ovalDrawable(final int[] colors, final int strokeColor,
                                           final int strokeWidth) {
        final GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, colors);
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setStroke(strokeWidth, strokeColor);
        return drawable;
    }

    private Button createBottomButton(final String text, final int[] faceColors,
                                      final int shadowColor) {
        final Button button = createButton(text);
        button.setTextSize(13);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setMaxLines(2);
        button.setElevation(dp(10));
        final GradientDrawable shadow = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{shadowColor, shadowColor});
        shadow.setCornerRadius(dp(16));
        final GradientDrawable face = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, faceColors);
        face.setCornerRadius(dp(16));
        face.setStroke(dp(1), Color.argb(150, 255, 255, 255));
        final LayerDrawable layers = new LayerDrawable(new Drawable[]{shadow, face});
        layers.setLayerInset(1, 0, 0, 0, dp(6));
        button.setBackground(layers);
        return button;
    }

    private LinearLayout.LayoutParams bottomButtonParams() {
        final LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
        params.topMargin = dp(9);
        return params;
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
            startActivityForResult(permissionIntent, REQUEST_ROUTE_VPN_PERMISSION);
        }
    }

    private void beginConnectFlow() {
        if (connectFlowPending || busy) {
            return;
        }
        try {
            final Intent permissionIntent = VpnService.prepare(this);
            if (permissionIntent == null) {
                connectFlowPending = true;
                renderControls();
                adManager.showConnectAd(() -> {
                    connectFlowPending = false;
                    connect();
                });
            } else {
                connectFlowPending = true;
                renderControls();
                startActivityForResult(permissionIntent, REQUEST_VPN_PERMISSION);
            }
        } catch (Exception exception) {
            connectFlowPending = false;
            initializationWarning = "Не удалось запросить VPN-разрешение: "
                    + errorMessage(exception);
            renderControls();
        }
    }

    private void connect() {
        connectionError = null;
        setBusy(true, "Получение профиля и подключение...");
        EXECUTOR.execute(() -> {
            try {
                final Config config = getOrFetchProfile();
                getBackend().setState(TUNNEL, Tunnel.State.UP, config);
                ensureSessionActive();
                runOnUiThread(() -> {
                    connected = true;
                    connectionError = null;
                    sessionExpirationDisconnectPending = false;
                    setBusy(false, "Подключено");
                    adManager.preloadAds();
                    renderControls();
                });
            } catch (Exception exception) {
                runOnUiThread(() -> {
                    connected = false;
                    connectionError = connectionFailureMessage(
                            "Не удалось подключиться", exception);
                    setBusy(false, connectionError);
                    renderControls();
                });
            }
        });
    }

    private Config getOrFetchProfile() throws IOException, JSONException, BadConfigException {
        final File profileFile = profileFile();
        final SharedPreferences preferences =
                getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE);
        if (profileFile.isFile()
                && preferences.getInt(PROFILE_CACHE_VERSION_KEY, 0) == PROFILE_CACHE_VERSION) {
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
        getSharedPreferences(PREFERENCES_FILE, MODE_PRIVATE)
                .edit()
                .putInt(PROFILE_CACHE_VERSION_KEY, PROFILE_CACHE_VERSION)
                .apply();
    }

    private File profileFile() {
        return new File(getFilesDir(), PROFILE_FILE);
    }

    private void refreshRoute() {
        connectionError = null;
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
                    connectionError = null;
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
                        connectionError = connectionFailureMessage(
                                "Не удалось обновить маршрут", exception);
                        setBusy(false, connectionError);
                        renderControls();
                    });
                    return;
                }
                runOnUiThread(() -> {
                    connected = tunnelIsUp;
                    connectionError = connectionFailureMessage(
                            "Не удалось обновить маршрут", exception);
                    setBusy(false, connectionError);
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
        if (connected) {
            adManager.preloadAds();
        }
        if (!connected) {
            handler.removeCallbacks(sessionTicker);
            sessionExpirationDisconnectPending = false;
        }
        if (!busy) {
            if (connected) {
                updateSessionCountdown();
            } else if (connectionError == null) {
                statusText.setText("Отключено");
            }
        }
        renderControls();
    }

    private void setBusy(final boolean isBusy, final String status) {
        busy = isBusy;
        if (isBusy) {
            initializationWarning = null;
        }
        if (busy) {
            handler.removeCallbacks(sessionTicker);
        }
        if (statusText != null) {
            statusText.setText(status);
        }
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
        if (!busy) {
            final String connectionStatus;
            final int statusColor;
            if (connectionError != null) {
                connectionStatus = connectionError;
                statusColor = Color.rgb(235, 113, 63);
            } else if (initializationWarning != null) {
                connectionStatus = initializationWarning;
                statusColor = Color.rgb(235, 113, 63);
            } else if (connectFlowPending) {
                connectionStatus = "Подготовка защищенного канала...";
                statusColor = COLOR_TEXT_SECONDARY;
            } else {
                connectionStatus = connected
                        ? "ЗАЩИЩЕННОЕ СОЕДИНЕНИЕ АКТИВНО"
                        : "ЗАЩИЩЕННОЕ СОЕДИНЕНИЕ ОТКЛЮЧЕНО";
                statusColor = connected
                        ? Color.rgb(0, 230, 118) : Color.rgb(235, 113, 63);
            }
            statusText.setText(connectionStatus);
            statusText.setTextColor(statusColor);
        }
        orbLabel.setText(busy ? "ПОДОЖДИТЕ" : connected ? "ЗАЩИЩЕНО" : "НАЖМИТЕ");
        if (orbVisualizedConnected != connected) {
            if (connected) {
                orbTransition.startTransition(450);
                toggleKnob.animate().translationX(dp(38)).setDuration(350).start();
            } else {
                orbTransition.reverseTransition(450);
                toggleKnob.animate().translationX(0).setDuration(350).start();
            }
            orbVisualizedConnected = connected;
        }
        extendSessionButton.setEnabled(
                !busy && connected && !sessionExpirationDisconnectPending);
        refreshRouteButton.setEnabled(!busy);
        connectOrb.setEnabled(!busy && !connectFlowPending);
    }

    private String errorMessage(final Exception exception) {
        return errorMessage((Throwable) exception);
    }

    private String errorMessage(final Throwable exception) {
        final String message = exception.getMessage();
        return message == null || message.trim().isEmpty()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private void showStartupError(final Throwable error) {
        initializationWarning = "Не удалось запустить приложение: " + errorMessage(error);
        statusText = new TextView(this);
        statusText.setText(initializationWarning);
        statusText.setTextColor(COLOR_TEXT_PRIMARY);
        statusText.setTextSize(16);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(dp(24), dp(24), dp(24), dp(24));
        statusText.setBackgroundColor(COLOR_BACKGROUND);
        setContentView(statusText);
    }

    private void setAdDebugStatus(final String status) {
        if (!BuildConfig.DEBUG) {
            return;
        }
        runOnUiThread(() -> {
            if (adStatusText != null) {
                adStatusText.setText("Ad status: " + status);
            }
        });
    }

    private String connectionFailureMessage(final String prefix,
                                            final Exception exception) {
        final String message = prefix + ": " + errorMessage(exception);
        return BuildConfig.DEBUG
                ? message + "\nVPN API: " + BuildConfig.VPN_API_BASE_URL
                : message;
    }

}
