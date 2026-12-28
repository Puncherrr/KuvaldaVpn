package com.kuvaldavpn.app;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;

import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener;
import com.startapp.sdk.adsbase.adlisteners.VideoListener;

import java.util.concurrent.atomic.AtomicBoolean;

final class AdManager {
    private static final String APP_ID_METADATA_KEY = "com.startapp.sdk.APPLICATION_ID";

    private Activity activity;
    private StartAppAd connectAd;
    private StartAppAd rewardedAd;
    private boolean initialized;
    private String initializationError;

    boolean init(final Activity activity) {
        this.activity = activity;
        try {
            final ApplicationInfo applicationInfo = activity.getPackageManager()
                    .getApplicationInfo(activity.getPackageName(), PackageManager.GET_META_DATA);
            final Bundle metadata = applicationInfo.metaData;
            final String appId = metadata == null ? null : metadata.getString(APP_ID_METADATA_KEY);
            if (appId == null || appId.trim().isEmpty()) {
                throw new IllegalStateException(
                        "Start.io application ID is missing from the manifest.");
            }

            StartAppSDK.init(activity, appId, false);
            StartAppAd.disableSplash();
            StartAppSDK.setTestAdsEnabled(BuildConfig.DEBUG);
            initialized = true;
            initializationError = null;
            return true;
        } catch (Exception | LinkageError error) {
            initialized = false;
            initializationError = errorMessage(error);
            return false;
        }
    }

    String getInitializationError() {
        return initializationError;
    }

    void preloadAds() {
        if (!initialized || activity == null) {
            return;
        }
        try {
            final StartAppAd nextConnectAd = new StartAppAd(activity);
            final StartAppAd nextRewardedAd = new StartAppAd(activity);
            connectAd = nextConnectAd;
            rewardedAd = nextRewardedAd;
            connectAd.loadAd(StartAppAd.AdMode.AUTOMATIC);
            rewardedAd.loadAd(StartAppAd.AdMode.REWARDED_VIDEO);
        } catch (Exception | LinkageError error) {
            connectAd = null;
            rewardedAd = null;
            initializationError = errorMessage(error);
        }
    }

    void showConnectAd(final Runnable onComplete) {
        final AtomicBoolean completed = new AtomicBoolean();
        final Runnable completeAndPreload = () -> {
            if (completed.compareAndSet(false, true)) {
                onComplete.run();
                preloadAds();
            }
        };

        try {
            if (!initialized || connectAd == null || !connectAd.isReady()) {
                completeAndPreload.run();
                return;
            }

            final boolean displayed = connectAd.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad ad) {
                    completeAndPreload.run();
                }

                @Override
                public void adDisplayed(final Ad ad) {
                }

                @Override
                public void adClicked(final Ad ad) {
                }

                @Override
                public void adNotDisplayed(final Ad ad) {
                    completeAndPreload.run();
                }
            });
            if (!displayed) {
                completeAndPreload.run();
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            completeAndPreload.run();
        }
    }

    void showRewardedAd(final Runnable onReward) {
        final AtomicBoolean completed = new AtomicBoolean();
        final Runnable completeAndPreload = () -> {
            if (completed.compareAndSet(false, true)) {
                onReward.run();
                preloadAds();
            }
        };

        try {
            if (!initialized || rewardedAd == null || !rewardedAd.isReady()) {
                completeAndPreload.run();
                return;
            }

            rewardedAd.setVideoListener(completeAndPreload::run);
            final boolean displayed = rewardedAd.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad ad) {
                    completeAndPreload.run();
                }

                @Override
                public void adDisplayed(final Ad ad) {
                }

                @Override
                public void adClicked(final Ad ad) {
                }

                @Override
                public void adNotDisplayed(final Ad ad) {
                    completeAndPreload.run();
                }
            });
            if (!displayed) {
                completeAndPreload.run();
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            completeAndPreload.run();
        }
    }

    void release() {
        initialized = false;
        activity = null;
        connectAd = null;
        rewardedAd = null;
    }

    private String errorMessage(final Throwable error) {
        final String message = error.getMessage();
        return message == null || message.trim().isEmpty()
                ? error.getClass().getSimpleName()
                : message;
    }
}
