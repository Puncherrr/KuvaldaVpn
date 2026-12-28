package com.kuvaldavpn.app;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdEventListener;
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener;
import com.startapp.sdk.adsbase.adlisteners.VideoListener;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class AdManager {
    private static final long AD_LOAD_TIMEOUT_MS = 15_000;
    private static final long AD_DISPLAY_TIMEOUT_MS = 60_000;

    private Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private StartAppAd connectAd;
    private StartAppAd rewardedAd;
    private boolean initialized;
    private boolean connectAdPending;
    private boolean rewardedAdPending;
    private boolean connectAdLoading;
    private boolean rewardedAdLoading;
    private int connectAdLoadAttempt;
    private int rewardedAdLoadAttempt;
    private Runnable connectAdLoadTimeout;
    private Runnable rewardedAdLoadTimeout;
    private final List<Runnable> connectAdLoadCallbacks = new ArrayList<>();
    private final List<Runnable> rewardedAdLoadCallbacks = new ArrayList<>();
    private String initializationError;
    private Consumer<String> debugStatusListener;

    boolean init(final Activity activity, final Consumer<String> debugStatusListener) {
        this.activity = activity;
        this.debugStatusListener = debugStatusListener;
        try {
            StartAppSDK.init(activity, "211277514", false);
            StartAppSDK.setTestAdsEnabled(BuildConfig.DEBUG);
            StartAppAd.disableSplash();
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
            loadConnectAd(null);
            loadRewardedAd(null);
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка загрузки рекламы");
        }
    }

    private void loadConnectAd(final Runnable onLoadFinished) {
        if (connectAd == null) {
            connectAd = new StartAppAd(activity);
        }
        if (onLoadFinished != null) {
            connectAdLoadCallbacks.add(onLoadFinished);
        }
        if (connectAd.isReady()) {
            dispatchLoadCallbacks(connectAdLoadCallbacks);
            return;
        }
        if (connectAdLoading) {
            return;
        }

        connectAdLoading = true;
        final int loadAttempt = ++connectAdLoadAttempt;
        connectAdLoadTimeout = () -> {
            if (loadAttempt != connectAdLoadAttempt || !connectAdLoading) {
                return;
            }
            connectAdLoading = false;
            connectAdLoadAttempt++;
            connectAdLoadTimeout = null;
            publishDebugStatus("Start.io: тайм-аут загрузки рекламы подключения");
            dispatchLoadCallbacks(connectAdLoadCallbacks);
        };
        handler.postDelayed(connectAdLoadTimeout, AD_LOAD_TIMEOUT_MS);
        try {
            publishDebugStatus("Start.io: загружаем рекламу подключения...");
            connectAd.loadAd(StartAppAd.AdMode.AUTOMATIC, new AdEventListener() {
                @Override
                public void onReceiveAd(final Ad ad) {
                    handler.post(() -> finishConnectAdLoad(loadAttempt, ad, true));
                }

                @Override
                public void onFailedToReceiveAd(final Ad ad) {
                    handler.post(() -> finishConnectAdLoad(loadAttempt, ad, false));
                }
            });
        } catch (Exception | LinkageError error) {
            connectAdLoading = false;
            connectAdLoadAttempt++;
            handler.removeCallbacks(connectAdLoadTimeout);
            connectAdLoadTimeout = null;
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка загрузки рекламы подключения — "
                    + initializationError);
            dispatchLoadCallbacks(connectAdLoadCallbacks);
        }
    }

    private void finishConnectAdLoad(final int loadAttempt, final Ad ad,
                                     final boolean loaded) {
        if (loadAttempt != connectAdLoadAttempt || !connectAdLoading) {
            return;
        }
        connectAdLoading = false;
        handler.removeCallbacks(connectAdLoadTimeout);
        connectAdLoadTimeout = null;
        if (loaded) {
            publishDebugStatus("Start.io: реклама подключения загружена");
        } else {
            publishAdFailure("подключения", ad);
        }
        dispatchLoadCallbacks(connectAdLoadCallbacks);
    }

    private void loadRewardedAd(final Runnable onLoadFinished) {
        if (rewardedAd == null) {
            rewardedAd = new StartAppAd(activity);
        }
        if (onLoadFinished != null) {
            rewardedAdLoadCallbacks.add(onLoadFinished);
        }
        if (rewardedAd.isReady()) {
            dispatchLoadCallbacks(rewardedAdLoadCallbacks);
            return;
        }
        if (rewardedAdLoading) {
            return;
        }

        rewardedAdLoading = true;
        final int loadAttempt = ++rewardedAdLoadAttempt;
        rewardedAdLoadTimeout = () -> {
            if (loadAttempt != rewardedAdLoadAttempt || !rewardedAdLoading) {
                return;
            }
            rewardedAdLoading = false;
            rewardedAdLoadAttempt++;
            rewardedAdLoadTimeout = null;
            publishDebugStatus("Start.io: тайм-аут загрузки видео");
            dispatchLoadCallbacks(rewardedAdLoadCallbacks);
        };
        handler.postDelayed(rewardedAdLoadTimeout, AD_LOAD_TIMEOUT_MS);
        try {
            publishDebugStatus("Start.io: загружаем видео...");
            rewardedAd.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, new AdEventListener() {
                @Override
                public void onReceiveAd(final Ad ad) {
                    handler.post(() -> finishRewardedAdLoad(loadAttempt, ad, true));
                }

                @Override
                public void onFailedToReceiveAd(final Ad ad) {
                    handler.post(() -> finishRewardedAdLoad(loadAttempt, ad, false));
                }
            });
        } catch (Exception | LinkageError error) {
            rewardedAdLoading = false;
            rewardedAdLoadAttempt++;
            handler.removeCallbacks(rewardedAdLoadTimeout);
            rewardedAdLoadTimeout = null;
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка загрузки видео — " + initializationError);
            dispatchLoadCallbacks(rewardedAdLoadCallbacks);
        }
    }

    private void finishRewardedAdLoad(final int loadAttempt, final Ad ad,
                                      final boolean loaded) {
        if (loadAttempt != rewardedAdLoadAttempt || !rewardedAdLoading) {
            return;
        }
        rewardedAdLoading = false;
        handler.removeCallbacks(rewardedAdLoadTimeout);
        rewardedAdLoadTimeout = null;
        if (loaded) {
            publishDebugStatus("Start.io: видео загружено");
        } else {
            publishAdFailure("видео", ad);
        }
        dispatchLoadCallbacks(rewardedAdLoadCallbacks);
    }

    private void dispatchLoadCallbacks(final List<Runnable> callbacks) {
        final List<Runnable> pending = new ArrayList<>(callbacks);
        callbacks.clear();
        for (final Runnable callback : pending) {
            callback.run();
        }
    }

    private void publishDebugStatus(final String status) {
        if (BuildConfig.DEBUG && debugStatusListener != null) {
            activity.runOnUiThread(() -> debugStatusListener.accept(status));
        }
    }

    void showConnectAd(final Runnable onComplete) {
        if (connectAdPending) {
            return;
        }
        connectAdPending = true;
        final AtomicBoolean completed = new AtomicBoolean();
        final Runnable[] completion = new Runnable[1];
        completion[0] = () -> {
            if (completed.compareAndSet(false, true)) {
                connectAdPending = false;
                handler.removeCallbacks(completion[0]);
                try {
                    onComplete.run();
                } finally {
                    preloadAds();
                }
            }
        };
        try {
            if (!initialized) {
                completion[0].run();
                return;
            }
            if (connectAd == null) {
                connectAd = new StartAppAd(activity);
            }
            final StartAppAd ad = connectAd;
            if (ad.isReady()) {
                showConnectAdNow(ad, completion[0]);
            } else {
                loadConnectAd(() -> {
                    if (!completed.get()) {
                        showConnectAdNow(ad, completion[0]);
                    }
                });
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка рекламы подключения — "
                    + initializationError);
            completion[0].run();
        }
    }

    private void showConnectAdNow(final StartAppAd ad, final Runnable onComplete) {
        try {
            handler.removeCallbacks(onComplete);
            handler.postDelayed(onComplete, AD_DISPLAY_TIMEOUT_MS);
            final boolean displayed = ad.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad hiddenAd) {
                    handler.post(onComplete);
                }

                @Override
                public void adDisplayed(final Ad displayedAd) {
                }

                @Override
                public void adClicked(final Ad clickedAd) {
                }

                @Override
                public void adNotDisplayed(final Ad failedAd) {
                    publishAdFailure("подключения", failedAd);
                    handler.post(onComplete);
                }
            });
            if (!displayed) {
                handler.post(onComplete);
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка показа рекламы — " + initializationError);
            handler.post(onComplete);
        }
    }

    void showRewardedAd(final Runnable onReward) {
        if (rewardedAdPending) {
            return;
        }
        rewardedAdPending = true;
        final AtomicBoolean finished = new AtomicBoolean();
        final AtomicBoolean rewarded = new AtomicBoolean();
        final Runnable[] finish = new Runnable[1];
        finish[0] = () -> {
            if (finished.compareAndSet(false, true)) {
                rewardedAdPending = false;
                handler.removeCallbacks(finish[0]);
                try {
                    if (rewarded.get()) {
                        onReward.run();
                    }
                } finally {
                    preloadAds();
                }
            }
        };
        try {
            if (!initialized) {
                publishDebugStatus("Start.io: реклама недоступна");
                finish[0].run();
                return;
            }
            if (rewardedAd == null) {
                rewardedAd = new StartAppAd(activity);
            }
            final StartAppAd ad = rewardedAd;
            if (ad.isReady()) {
                showRewardedAdNow(ad, rewarded, finish[0]);
            } else {
                loadRewardedAd(() -> {
                    if (!finished.get()) {
                        showRewardedAdNow(ad, rewarded, finish[0]);
                    }
                });
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка видео — " + initializationError);
            finish[0].run();
        }
    }

    private void showRewardedAdNow(final StartAppAd ad, final AtomicBoolean rewarded,
                                   final Runnable finish) {
        try {
            handler.removeCallbacks(finish);
            handler.postDelayed(finish, AD_DISPLAY_TIMEOUT_MS);
            ad.setVideoListener(() -> {
                rewarded.set(true);
                handler.post(finish);
            });
            final boolean displayed = ad.showAd(new AdDisplayListener() {
                @Override
                public void adHidden(final Ad hiddenAd) {
                    handler.post(finish);
                }

                @Override
                public void adDisplayed(final Ad displayedAd) {
                }

                @Override
                public void adClicked(final Ad clickedAd) {
                }

                @Override
                public void adNotDisplayed(final Ad failedAd) {
                    publishAdFailure("видео", failedAd);
                    handler.post(finish);
                }
            });
            if (!displayed) {
                handler.post(finish);
            }
        } catch (Exception | LinkageError error) {
            initializationError = errorMessage(error);
            publishDebugStatus("Start.io: ошибка показа видео — " + initializationError);
            handler.post(finish);
        }
    }

    private void publishAdFailure(final String placement, final Ad ad) {
        final String message = ad.getErrorMessage();
        publishDebugStatus("Start.io: ошибка загрузки " + placement
                + (message == null || message.trim().isEmpty()
                ? ""
                : " — " + message));
    }

    void release() {
        initialized = false;
        activity = null;
        connectAd = null;
        rewardedAd = null;
        connectAdLoading = false;
        rewardedAdLoading = false;
        connectAdLoadAttempt++;
        rewardedAdLoadAttempt++;
        handler.removeCallbacks(connectAdLoadTimeout);
        handler.removeCallbacks(rewardedAdLoadTimeout);
        connectAdLoadTimeout = null;
        rewardedAdLoadTimeout = null;
        connectAdLoadCallbacks.clear();
        rewardedAdLoadCallbacks.clear();
        debugStatusListener = null;
    }

    private String errorMessage(final Throwable error) {
        final String message = error.getMessage();
        return message == null || message.trim().isEmpty()
                ? error.getClass().getSimpleName()
                : message;
    }
}
