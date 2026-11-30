/*
 * Copyright (C) 2021 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.biometrics

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Point
import android.hardware.biometrics.BiometricFingerprintConstants
import android.hardware.biometrics.BiometricSourceType
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.repeatOnLifecycle
import com.android.app.animation.Interpolators
import com.android.keyguard.KeyguardUpdateMonitor
import com.android.keyguard.KeyguardUpdateMonitorCallback
import com.android.keyguard.logging.KeyguardLogger
import com.android.settingslib.Utils
import com.android.systemui.CoreStartable
import com.android.systemui.Flags.lightRevealMigration
import com.android.systemui.biometrics.data.repository.FacePropertyRepository
import com.android.systemui.biometrics.shared.model.UdfpsOverlayParams
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.deviceentry.domain.interactor.AuthRippleInteractor
import com.android.systemui.keyguard.ScreenLifecycle
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.keyguard.shared.model.BiometricUnlockSource
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.res.R
import com.android.systemui.statusbar.CircleReveal
import com.android.systemui.statusbar.LiftReveal
import com.android.systemui.statusbar.LightRevealEffect
import com.android.systemui.statusbar.LightRevealScrim
import com.android.systemui.statusbar.NotificationShadeWindowController
import com.android.systemui.statusbar.commandline.Command
import com.android.systemui.statusbar.commandline.CommandRegistry
import com.android.systemui.statusbar.phone.BiometricUnlockController
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.util.ViewController
import java.io.PrintWriter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider

/**
 * Controls two ripple effects:
 * 1. Unlocked ripple: shows when authentication is successful
 * 2. UDFPS dwell ripple: shows when the user has their finger down on the UDFPS area and reacts to
 *    errors and successes
 *
 * The ripple uses the accent color of the current theme.
 */
@SysUISingleton
class AuthRippleController
@Inject
constructor(
    private val sysuiContext: Context,
    private val authController: AuthController,
    private val configurationController: ConfigurationController,
    private val keyguardUpdateMonitor: KeyguardUpdateMonitor,
    private val keyguardStateController: KeyguardStateController,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val screenLifecycle: ScreenLifecycle,
    private val commandRegistry: CommandRegistry,
    private val notificationShadeWindowController: NotificationShadeWindowController,
    private val udfpsControllerProvider: Provider<UdfpsController>,
    private val statusBarStateController: StatusBarStateController,
    private val displayMetrics: DisplayMetrics,
    private val logger: KeyguardLogger,
    private val biometricUnlockController: BiometricUnlockController,
    private val lightRevealScrim: LightRevealScrim,
    private val authRippleInteractor: AuthRippleInteractor,
    private val facePropertyRepository: FacePropertyRepository,
    rippleView: AuthRippleView?,
) :
    ViewController<AuthRippleView>(rippleView),
    CoreStartable,
    KeyguardStateController.Callback,
    WakefulnessLifecycle.Observer,
    ScreenLifecycle.Observer {

    @VisibleForTesting internal var startLightRevealScrimOnKeyguardFadingAway = false
    var lightRevealScrimAnimator: ValueAnimator? = null
    var fingerprintSensorLocation: Point? = null
    private var faceSensorLocation: Point? = null
    private var circleReveal: LightRevealEffect? = null
    private val lightRevealWindowToken = Any()
    private var ownedReveal: LightRevealEffect? = null
    private var waitForScreenOn = false
    private var revealDelayElapsed = false
    private val revealDelayFinished = Runnable {
        revealDelayElapsed = true
        maybeStartLightReveal()
    }

    // Knock-on (touch firmware double tap) wakes arrive as a wake key; position comes from sysfs
    private val knockPositionPath =
        sysuiContext.resources.getString(R.string.config_knockWakePositionPath)
    private val knockExecutor by lazy {
        Executors.newSingleThreadExecutor { Thread(it, "KnockReveal").apply { isDaemon = true } }
    }
    private var knockRead: Future<Point?>? = null
    // Never leave the scrim closed if screen-on is missed
    private val knockRevealTimeout = Runnable {
        if (lightRevealScrimAnimator == null) cancelLightReveal()
    }

    private var udfpsController: UdfpsController? = null
    private var udfpsRadius: Float = -1f

    override fun start() {
        init()
    }

    init {
        rippleView?.repeatWhenAttached {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.CREATED) {
                authRippleInteractor.showUnlockRipple.collect { biometricUnlockSource ->
                    if (biometricUnlockSource == BiometricUnlockSource.FINGERPRINT_SENSOR) {
                        showUnlockRippleInternal(BiometricSourceType.FINGERPRINT)
                    } else {
                        showUnlockRippleInternal(BiometricSourceType.FACE)
                    }
                }
            }
        }
    }

    @VisibleForTesting
    public override fun onViewAttached() {
        authController.addCallback(authControllerCallback)
        updateRippleColor()
        updateUdfpsDependentParams()
        udfpsController?.addCallback(udfpsControllerCallback)
        configurationController.addCallback(configurationChangedListener)
        keyguardUpdateMonitor.registerCallback(keyguardUpdateMonitorCallback)
        keyguardStateController.addCallback(this)
        wakefulnessLifecycle.addObserver(this)
        screenLifecycle.addObserver(this)
        commandRegistry.registerCommand("auth-ripple") { AuthRippleCommand() }
    }

    @VisibleForTesting
    public override fun onViewDetached() {
        udfpsController?.removeCallback(udfpsControllerCallback)
        authController.removeCallback(authControllerCallback)
        keyguardUpdateMonitor.removeCallback(keyguardUpdateMonitorCallback)
        configurationController.removeCallback(configurationChangedListener)
        keyguardStateController.removeCallback(this)
        wakefulnessLifecycle.removeObserver(this)
        screenLifecycle.removeObserver(this)
        cancelLightReveal()
        commandRegistry.unregisterCommand("auth-ripple")

        notificationShadeWindowController.setForcePluginOpen(false, this)
    }

    private fun showUnlockRippleInternal(biometricSourceType: BiometricSourceType) {
        val keyguardNotShowing = !keyguardStateController.isShowing
        val unlockNotAllowed =
            !keyguardUpdateMonitor.isUnlockingWithBiometricAllowed(biometricSourceType)
        if (keyguardNotShowing || unlockNotAllowed) {
            logger.notShowingUnlockRipple(keyguardNotShowing, unlockNotAllowed)
            return
        }

        updateSensorLocation()
        if (biometricSourceType == BiometricSourceType.FINGERPRINT) {
            fingerprintSensorLocation?.let {
                mView.setFingerprintSensorLocation(it, udfpsRadius)
                circleReveal =
                    CircleReveal(
                        it.x,
                        it.y,
                        0,
                        Math.max(
                            Math.max(it.x, displayMetrics.widthPixels - it.x),
                            Math.max(it.y, displayMetrics.heightPixels - it.y),
                        ),
                    )
                logger.showingUnlockRippleAt(it.x, it.y, "FP sensor radius: $udfpsRadius")
                showUnlockedRipple(
                    biometricUnlockController.mode == BiometricUnlockController.MODE_WAKE_AND_UNLOCK
                )
            }
        } else if (biometricSourceType == BiometricSourceType.FACE) {
            faceSensorLocation?.let {
                mView.setSensorLocation(it)
                circleReveal =
                    CircleReveal(
                        it.x,
                        it.y,
                        0,
                        Math.max(
                            Math.max(it.x, displayMetrics.widthPixels - it.x),
                            Math.max(it.y, displayMetrics.heightPixels - it.y),
                        ),
                    )
                logger.showingUnlockRippleAt(it.x, it.y, "Face unlock ripple")
                showUnlockedRipple()
            }
        }
    }

    private fun showUnlockedRipple(gateOnScreenOn: Boolean = false) {
        cancelLightReveal()
        notificationShadeWindowController.setForcePluginOpen(true, this)

        // This code path is not used if the KeyguardTransitionRepository is managing the light
        // reveal scrim.
        if (!lightRevealMigration()) {
            if (statusBarStateController.isDozing || biometricUnlockController.isWakeAndUnlock) {
                circleReveal?.let {
                    ownedReveal = it
                    waitForScreenOn = gateOnScreenOn
                    revealDelayElapsed = false
                    notificationShadeWindowController.setForcePluginOpen(
                        true,
                        lightRevealWindowToken,
                    )
                    lightRevealScrim.revealAmount = 0f
                    lightRevealScrim.revealEffect = it
                    startLightRevealScrimOnKeyguardFadingAway = true
                }
            }
        }

        mView.startUnlockedRipple(
            /* end runnable */
            Runnable { notificationShadeWindowController.setForcePluginOpen(false, this) }
        )
    }

    override fun onKeyguardFadingAwayChanged() {
        if (
            lightRevealMigration() ||
                !keyguardStateController.isKeyguardFadingAway ||
                !startLightRevealScrimOnKeyguardFadingAway
        ) {
            return
        }
        startLightRevealScrimOnKeyguardFadingAway = false
        // Preserve animator scaling, and let the fade delay overlap the screen wake.
        val delay =
            (keyguardStateController.keyguardFadingAwayDelay * ValueAnimator.getDurationScale())
                .toLong()
        lightRevealScrim.postDelayed(revealDelayFinished, delay)
    }

    override fun onScreenTurnedOn() {
        maybeStartLightReveal()
    }

    override fun onStartedWakingUp() {
        if (
            lightRevealMigration() ||
                ownedReveal != null ||
                knockPositionPath.isEmpty() ||
                wakefulnessLifecycle.lastWakeReason != PowerManager.WAKE_REASON_WAKE_KEY
        ) {
            return
        }
        val display = mView.display ?: return
        val point = readKnockPosition()?.let { scaleKnockPosition(it, display) } ?: return
        val size = Point().also { display.getRealSize(it) }
        val reveal =
            CircleReveal(
                point.x,
                point.y,
                0,
                Math.max(
                    Math.max(point.x, size.x - point.x),
                    Math.max(point.y, size.y - point.y),
                ),
            )
        logger.showingUnlockRippleAt(point.x, point.y, "Knock wake reveal")
        ownedReveal = reveal
        waitForScreenOn = true
        revealDelayElapsed = true
        notificationShadeWindowController.setForcePluginOpen(true, lightRevealWindowToken)
        lightRevealScrim.revealAmount = 0f
        lightRevealScrim.revealEffect = reveal
        lightRevealScrim.postDelayed(knockRevealTimeout, KNOCK_REVEAL_TIMEOUT)
        maybeStartLightReveal()
    }

    // The node clears on read; bound the wait so a busy touch driver can't stall the wake
    private fun readKnockPosition(): Point? {
        if (knockRead?.isDone == false) return null
        val read =
            knockExecutor.submit<Point?> { parseKnockPosition(File(knockPositionPath).readText()) }
        knockRead = read
        return try {
            read.get(KNOCK_READ_TIMEOUT, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Knock position read failed: $e")
            null
        }
    }

    // Last "x y" line; 0,0 means already consumed
    private fun parseKnockPosition(data: String): Point? =
        data
            .lineSequence()
            .mapNotNull { line ->
                val xy = line.trim().split(Regex("\\s+"))
                if (xy.size != 2) return@mapNotNull null
                val x = xy[0].toIntOrNull() ?: return@mapNotNull null
                val y = xy[1].toIntOrNull() ?: return@mapNotNull null
                Point(x, y).takeIf { x > 0 || y > 0 }
            }
            .lastOrNull()

    // Touch panel reports in native-mode pixels, portrait
    private fun scaleKnockPosition(point: Point, display: Display): Point? {
        if (display.rotation != Surface.ROTATION_0) return null
        val native = display.supportedModes.maxByOrNull { it.physicalWidth } ?: return null
        if (point.x !in 0 until native.physicalWidth || point.y !in 0 until native.physicalHeight) {
            return null
        }
        val size = Point().also { display.getRealSize(it) }
        return Point(
            point.x * size.x / native.physicalWidth,
            point.y * size.y / native.physicalHeight,
        )
    }

    private fun maybeStartLightReveal() {
        val effect = ownedReveal ?: return
        if (
            !revealDelayElapsed ||
                lightRevealScrimAnimator != null ||
                (waitForScreenOn && screenLifecycle.screenState != ScreenLifecycle.SCREEN_ON)
        ) {
            return
        }
        if (lightRevealScrim.revealEffect != effect) {
            cancelLightReveal()
            return
        }
        val animator =
            ValueAnimator.ofFloat(.1f, 1f).apply {
                interpolator = Interpolators.LINEAR_OUT_SLOW_IN
                duration = RIPPLE_ANIMATION_DURATION
                addUpdateListener { animation ->
                    if (lightRevealScrim.revealEffect != effect) {
                        cancel()
                        return@addUpdateListener
                    }
                    lightRevealScrim.revealAmount = animation.animatedValue as Float
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            finishLightReveal()
                        }
                    }
                )
            }
        lightRevealScrimAnimator = animator
        animator.start()
    }

    private fun finishLightReveal() {
        lightRevealScrim.removeCallbacks(revealDelayFinished)
        lightRevealScrim.removeCallbacks(knockRevealTimeout)
        if (ownedReveal != null && lightRevealScrim.revealEffect == ownedReveal) {
            lightRevealScrim.revealAmount = 1f
            lightRevealScrim.revealEffect = LiftReveal
        }
        ownedReveal = null
        lightRevealScrimAnimator = null
        startLightRevealScrimOnKeyguardFadingAway = false
        revealDelayElapsed = false
        waitForScreenOn = false
        notificationShadeWindowController.setForcePluginOpen(false, lightRevealWindowToken)
    }

    private fun cancelLightReveal() {
        lightRevealScrimAnimator?.cancel()
        finishLightReveal()
    }

    /** Includes the pending reveal so keyguard cleanup cannot uncover it before screen-on. */
    fun isAnimatingLightRevealScrim(): Boolean = ownedReveal != null

    override fun onStartedGoingToSleep() {
        cancelLightReveal()
    }

    fun updateSensorLocation() {
        fingerprintSensorLocation = authController.fingerprintSensorLocation
        faceSensorLocation = facePropertyRepository.sensorLocation.value
    }

    private fun updateRippleColor() {
        mView.setLockScreenColor(
            Utils.getColorAttrDefaultColor(sysuiContext, R.attr.wallpaperTextColorAccent)
        )
    }

    private fun showDwellRipple() {
        updateSensorLocation()
        fingerprintSensorLocation?.let {
            mView.setFingerprintSensorLocation(it, udfpsRadius)
            mView.startDwellRipple(statusBarStateController.isDozing)
        }
    }

    private val keyguardUpdateMonitorCallback =
        object : KeyguardUpdateMonitorCallback() {
            override fun onBiometricAuthenticated(
                userId: Int,
                biometricSourceType: BiometricSourceType,
                isStrongBiometric: Boolean,
            ) {
                if (biometricSourceType == BiometricSourceType.FINGERPRINT) {
                    mView.fadeDwellRipple()
                }
            }

            override fun onBiometricAuthFailed(biometricSourceType: BiometricSourceType) {
                if (biometricSourceType == BiometricSourceType.FINGERPRINT) {
                    mView.retractDwellRipple()
                }
            }

            override fun onBiometricAcquired(
                biometricSourceType: BiometricSourceType,
                acquireInfo: Int,
            ) {
                if (
                    biometricSourceType == BiometricSourceType.FINGERPRINT &&
                        BiometricFingerprintConstants.shouldDisableUdfpsDisplayMode(acquireInfo) &&
                        acquireInfo != BiometricFingerprintConstants.FINGERPRINT_ACQUIRED_GOOD
                ) {
                    // received an 'acquiredBad' message, so immediately retract
                    mView.retractDwellRipple()
                }
            }

            override fun onKeyguardBouncerStateChanged(bouncerIsOrWillBeShowing: Boolean) {
                if (bouncerIsOrWillBeShowing) {
                    mView.fadeDwellRipple()
                }
            }
        }

    private val configurationChangedListener =
        object : ConfigurationController.ConfigurationListener {
            override fun onUiModeChanged() {
                updateRippleColor()
            }

            override fun onThemeChanged() {
                updateRippleColor()
            }
        }

    private val udfpsControllerCallback =
        object : UdfpsController.Callback {
            override fun onFingerDown() {
                // only show dwell ripple for device entry
                if (keyguardUpdateMonitor.isFingerprintDetectionRunning) {
                    showDwellRipple()
                }
            }

            override fun onFingerUp() {
                mView.retractDwellRipple()
            }
        }

    private val authControllerCallback =
        object : AuthController.Callback {
            override fun onAllAuthenticatorsRegistered(modality: Int) {
                updateUdfpsDependentParams()
            }

            override fun onUdfpsLocationChanged(udfpsOverlayParams: UdfpsOverlayParams) {
                updateUdfpsDependentParams()
            }
        }

    private fun updateUdfpsDependentParams() {
        authController.udfpsProps?.let {
            if (it.size > 0) {
                udfpsController = udfpsControllerProvider.get()
                udfpsRadius = authController.udfpsRadius

                if (mView.isAttachedToWindow) {
                    udfpsController?.addCallback(udfpsControllerCallback)
                }
            }
        }
    }

    inner class AuthRippleCommand : Command {
        override fun execute(pw: PrintWriter, args: List<String>) {
            if (args.isEmpty()) {
                invalidCommand(pw)
            } else {
                when (args[0]) {
                    "dwell" -> {
                        showDwellRipple()
                        pw.println(
                            "lock screen dwell ripple: " +
                                "\n\tsensorLocation=$fingerprintSensorLocation" +
                                "\n\tudfpsRadius=$udfpsRadius"
                        )
                    }
                    "fingerprint" -> {
                        pw.println("fingerprint ripple sensorLocation=$fingerprintSensorLocation")
                        showUnlockRippleInternal(BiometricSourceType.FINGERPRINT)
                    }
                    "face" -> {
                        // note: only shows when about to proceed to the home screen
                        pw.println("face ripple sensorLocation=$faceSensorLocation")
                        showUnlockRippleInternal(BiometricSourceType.FACE)
                    }
                    "custom" -> {
                        if (
                            args.size != 3 ||
                                args[1].toFloatOrNull() == null ||
                                args[2].toFloatOrNull() == null
                        ) {
                            invalidCommand(pw)
                            return
                        }
                        pw.println("custom ripple sensorLocation=" + args[1] + ", " + args[2])
                        mView.setSensorLocation(Point(args[1].toInt(), args[2].toInt()))
                        showUnlockedRipple()
                    }
                    else -> invalidCommand(pw)
                }
            }
        }

        override fun help(pw: PrintWriter) {
            pw.println("Usage: adb shell cmd statusbar auth-ripple <command>")
            pw.println("Available commands:")
            pw.println("  dwell")
            pw.println("  fingerprint")
            pw.println("  face")
            pw.println("  custom <x-location: int> <y-location: int>")
        }

        private fun invalidCommand(pw: PrintWriter) {
            pw.println("invalid command")
            help(pw)
        }
    }

    companion object {
        const val RIPPLE_ANIMATION_DURATION: Long = 600
        const val KNOCK_READ_TIMEOUT: Long = 20
        const val KNOCK_REVEAL_TIMEOUT: Long = 1000
        const val TAG = "AuthRippleController"
    }
}
