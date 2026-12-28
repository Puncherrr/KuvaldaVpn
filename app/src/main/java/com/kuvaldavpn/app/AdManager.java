package com.kuvaldavpn.app;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.widget.TextView;

import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener;
import com.startapp.sdk.adsbase.adlisteners.VideoListener;

import java.util.function.BooleanSupplier;

final class AdManager {
    private static final long CONNECT_AD_WAIT_LIMIT_MS = 2500;
    private static final long CONNECT_AD_POLL_INTERVAL_MS = 300;
    private static final String APP_ID_METADATA_KEY = "com.startapp.sdk.APPLICATION_ID";

    private Activity activity;
    private Handler handler;
    private TextView statusText;
    private BooleanSupplier vpnConnected;
    private StartAppAd connectAd;
    private StartAppAd rewardedAd;
    private Runnable pendingConnectCheck;
    private Runnable pendingConnectCompletion;
    private long connectWaitStartedAt;
    private boolean connectCompletionDelivered;

    void init(final Activity activity, final Handler handler, final TextView statusText,
              final BooleanSupplier vpnConnected) {
        this.activity = activity;
        this.handler = handler;
        this.statusText = statusText;
        this.vpnConnected = vpnConnected;

        final String appId;
        try {
            final ApplicationInfo applicationInfo = activity.getPackageManager()
                    .getApplicationInfo(activity.getPackageName(), PackageManager.GET_META_DATA);
            final Bundle metadata = applicationInfo.metaData;
            appId = metadata == null ? null : metadata.getString(APP_ID_METADATA_KEY);
        } catch (PackageManager.NameNotFoundException exception) {
            throw new IllegalStateException("Start.io application metadata is unavailable.",
                    exception);
        }
        if (appId == null || appId.trim().isEmpty()) {
            throw new IllegalStateException("Start.io application ID is missing from the manifest.");
        }

        StartAppSDK.init(activity, appId, false);
        StartAppSDK.setTestAdsEnabled(BuildConfig.DEBUG);
        StartAppAd.disableSplash();
    }

    void preloadAds() {
        if (activity == null || vpnConnected.getAsBoolean()) {
            return;
        }
        connectAd = new StartAppAd(activity);
        rewardedAd = new StartAppAd(activity);
        connectAd.loadAd(StartAppAd.AdMode.AUTOMATIC);
        rewardedAd.loadAd(StartAppAd.AdMode.REWARDED_VIDEO);
    }

    void showConnectInterstitial(final Runnable onComplete) {
        if (pendingConnectCompletion != null) {
            return;
        }
        pendingConnectCompletion = onComplete;
        connectCompletionDelivered = false;
        connectWaitStartedAt = android.os.SystemClock.elapsedRealtime();
        statusText.setText("Подготовка защищенного канала...");
        checkConnectAd();
    }

    private void checkConnectAd() {
        if (connectAd != null && connectAd.isReady()) {
            showReadyConnectAd();
            return;
        }

        final long elapsed = android.os.SystemClock.elapsedRealtime() - connectWaitStartedAt;
        if (elapsed >= CONNECT_AD_WAIT_LIMIT_MS) {
            completeConnectFlow();
            preloadAds();
            return;
        }

        pendingConnectCheck = this::checkConnectAd;
        handler.postDelayed(pendingConnectCheck,
                Math.min(CONNECT_AD_POLL_INTERVAL_MS, CONNECT_AD_WAIT_LIMIT_MS - elapsed));
    }

    private void showReadyConnectAd() {
        cancelConnectCheck();
        final boolean displayed = connectAd.showAd(new AdDisplayListener() {
            @Override
            public void adHidden(final Ad ad) {
                completeConnectFlow();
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
                completeConnectFlow();
                preloadAds();
            }
        });
        if (!displayed) {
            completeConnectFlow();
            preloadAds();
        }
    }

    private void completeConnectFlow() {
        cancelConnectCheck();
        if (connectCompletionDelivered) {
            return;
        }
        connectCompletionDelivered = true;
        final Runnable completion = pendingConnectCompletion;
        pendingConnectCompletion = null;
        if (completion != null) {
            completion.run();
        }
    }

    private void cancelConnectCheck() {
        if (pendingConnectCheck != null && handler != null) {
            handler.removeCallbacks(pendingConnectCheck);
            pendingConnectCheck = null;
        }
    }

    void showRewardedVideo(final Runnable onReward) {
        if (rewardedAd == null || !rewardedAd.isReady()) {
            onReward.run();
            preloadAds();
            return;
        }

        rewardedAd.setVideoListener(new VideoListener() {
            @Override
            public void onVideoCompleted() {
                activity.runOnUiThread(() -> onReward.run());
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

    void release() {
        cancelConnectCheck();
        activity = null;
        statusText = null;
        handler = null;
        connectAd = null;
        rewardedAd = null;
        pendingConnectCompletion = null;
    }
}
