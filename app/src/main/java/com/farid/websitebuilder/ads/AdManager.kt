package com.farid.websitebuilder.ads

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import com.farid.websitebuilder.BuildConfig
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform

/**
 * AdMob banner + interstitial.
 *
 * IDs come from BuildConfig (env ADMOB_APP_ID / ADMOB_BANNER_UNIT_ID /
 * ADMOB_INTERSTITIAL_UNIT_ID at build time), defaulting to the owner's
 * real AdMob app + ad units. Owner must register his own phone as a
 * test device in AdMob and never click his own ads.
 * Publisher: pub-9495063386887262 (see public/app-ads.txt).
 */
object AdManager {
    private var initialized = false
    private var banner: AdView? = null
    private var interstitial: InterstitialAd? = null
    private var lastInterstitialMs = 0L
    private var tabSwitches = 0
    private var bannerRetries = 0
    private var bannerLoaded = false
    // Stored, not just applied: an async load completing after the
    // user moved to Keys/Connectors must not re-show the banner.
    private var bannerAllowed = true
    private var bannerContainer: FrameLayout? = null
    private var bannerRetryRunnable: Runnable? = null
    private var lastInterstitialAttemptMs = 0L
    private var lastBannerAttemptMs = 0L

    fun init(activity: Activity, container: FrameLayout) {
        if (initialized) { attachBanner(activity, container); return }
        val params = ConsentRequestParameters.Builder().build()
        val consent = UserMessagingPlatform.getConsentInformation(activity)
        consent.requestConsentInfoUpdate(activity, params, {
            if (activity.isFinishing || activity.isDestroyed) return@requestConsentInfoUpdate
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) {
                if (!activity.isFinishing && !activity.isDestroyed &&
                    consent.canRequestAds()) start(activity, container)
            }
        }, {
            // Consent lookup failed (offline etc.): only start if a
            // previous session already granted consent.
            if (!activity.isFinishing && !activity.isDestroyed &&
                consent.canRequestAds()) start(activity, container)
        })
        if (consent.canRequestAds()) start(activity, container)
    }

    private fun start(activity: Activity, container: FrameLayout) {
        if (initialized) { attachBanner(activity, container); return }
        initialized = true
        // Warm-up: no interstitial in the first 5 minutes after start.
        lastInterstitialMs = System.currentTimeMillis()
        MobileAds.initialize(activity) {
            if (activity.isFinishing || activity.isDestroyed) return@initialize
            attachBanner(activity, container)
            loadInterstitial(activity)
        }
    }

    private fun attachBanner(activity: Activity, container: FrameLayout) {
        if (activity.isFinishing || activity.isDestroyed) return
        bannerContainer = container
        if (banner?.parent === container && banner?.context === activity) return
        if (banner != null && banner?.context !== activity) {
            banner?.destroy(); banner = null; bannerRetries = 0
        }
        val adView = banner ?: AdView(activity).apply {
            adUnitId = BuildConfig.ADMOB_BANNER_UNIT_ID
            setAdSize(AdSize.BANNER)
            adListener = object : AdListener() {
                override fun onAdLoaded() {
                    bannerRetries = 0
                    bannerLoaded = true
                    cancelBannerRetry()
                    bannerContainer?.visibility =
                        if (bannerAllowed) View.VISIBLE else View.GONE
                }
                override fun onAdFailedToLoad(error: LoadAdError) {
                    bannerLoaded = false
                    // No dead 50dp strip when there is no fill.
                    bannerContainer?.visibility = View.GONE
                    if (bannerRetries < 3) {
                        bannerRetries++
                        cancelBannerRetry()
                        val target = container
                        val retry = Runnable {
                            bannerRetryRunnable = null
                            if (initialized && banner?.parent === target) {
                                lastBannerAttemptMs =
                                    System.currentTimeMillis()
                                banner?.loadAd(AdRequest.Builder().build())
                            }
                        }
                        bannerRetryRunnable = retry
                        target.postDelayed(retry, 30_000L)
                    }
                }
            }
        }
        banner = adView
        (adView.parent as? android.view.ViewGroup)?.removeView(adView)
        container.removeAllViews()
        container.addView(adView)
        lastBannerAttemptMs = System.currentTimeMillis()
        adView.loadAd(AdRequest.Builder().build())
    }

    private fun loadInterstitial(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        lastInterstitialAttemptMs = System.currentTimeMillis()
        InterstitialAd.load(
            activity, BuildConfig.ADMOB_INTERSTITIAL_UNIT_ID,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) { interstitial = ad }
                override fun onAdFailedToLoad(error: LoadAdError) { interstitial = null }
            },
        )
    }

    /** Natural break only: every 6th tab switch, max once per 5 minutes. */
    fun onTabSwitch(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        tabSwitches++
        val now = System.currentTimeMillis()
        // A failed first load (offline launch) must not kill
        // interstitials for the whole session: retry on a natural
        // break, at most once a minute.
        if (interstitial == null && initialized &&
            now - lastInterstitialAttemptMs > 60_000L) {
            loadInterstitial(activity)
        }
        val ad = interstitial ?: return
        if (tabSwitches % 6 != 0 || now - lastInterstitialMs < 5 * 60_000L) return
        lastInterstitialMs = now
        interstitial = null
        val activityRef = java.lang.ref.WeakReference(activity)
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                activityRef.get()?.let { if (initialized) loadInterstitial(it) }
            }
            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                activityRef.get()?.let { if (initialized) loadInterstitial(it) }
            }
        }
        ad.show(activity)
    }

    /** Show/hide the loaded banner (hidden on Keys/Connectors). */
    fun setBannerAllowed(container: FrameLayout, allowed: Boolean) {
        bannerAllowed = allowed
        bannerContainer = container
        container.visibility =
            if (allowed && bannerLoaded) View.VISIBLE else View.GONE
    }

    /** UMP privacy-options entry point (Settings). */
    fun showPrivacyOptions(activity: Activity) {
        UserMessagingPlatform.showPrivacyOptionsForm(activity) { }
    }

    fun pause() = banner?.pause()
    fun resume() {
        banner?.resume()
        // Banner retries cap at 3x30s; without this a no-fill /
        // offline launch leaves no banner for the whole session.
        // On return to the app, one fresh attempt per minute.
        val now = System.currentTimeMillis()
        if (initialized && !bannerLoaded &&
            now - lastBannerAttemptMs > 60_000L) {
            bannerRetries = 0
            lastBannerAttemptMs = now
            banner?.loadAd(AdRequest.Builder().build())
        }
    }
    private fun cancelBannerRetry() {
        bannerRetryRunnable?.let { retry ->
            bannerContainer?.removeCallbacks(retry)
        }
        bannerRetryRunnable = null
    }
    fun destroy() {
        cancelBannerRetry()
        banner?.destroy(); banner = null
        interstitial?.fullScreenContentCallback = null
        interstitial = null
        initialized = false
        tabSwitches = 0
        lastInterstitialMs = 0L
        bannerRetries = 0
        bannerLoaded = false
        bannerAllowed = true
        bannerContainer = null
        lastInterstitialAttemptMs = 0L
        lastBannerAttemptMs = 0L
    }
}
