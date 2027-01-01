package top.jman.jmbrowser

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Probes PICO OS 6 2D-panel hand-tracking capabilities honestly at runtime and hosts
 * [FistReleaseDetector] for 5-finger fist-close -> fist-open fullscreen toggling.
 */
class PicoHandTrackingBridge(
    private val context: Context,
    private val onFistReleaseFullscreen: () -> Unit,
) {
    companion object {
        private const val TAG = "JMBrowserHand"
        const val PERM_PICO_HAND = "com.picovr.permission.HAND_TRACKING"
        const val PERM_ANDROID_HAND = "android.permission.HAND_TRACKING"
    }

    data class CapabilityReport(
        val handPermissionGranted: Boolean,
        val spatialSdkPresent: Boolean,
        val openXrLoaderPresent: Boolean,
        val supports26JointIn2dPanel: Boolean,
        val summary: String,
    )

    val fistDetector = FistReleaseDetector()
    var capability: CapabilityReport = CapabilityReport(
        handPermissionGranted = false,
        spatialSdkPresent = false,
        openXrLoaderPresent = false,
        supports26JointIn2dPanel = false,
        summary = "未检测",
    )
        private set

    fun probe(): CapabilityReport {
        val hasPerm = hasPerm(PERM_PICO_HAND) || hasPerm(PERM_ANDROID_HAND)
        val spatialClass = runCatching {
            Class.forName("com.pico.spatial.tracking.hand.HandTrackingProvider")
        }.getOrNull()
        val requiresFullSpace = spatialClass?.annotations?.any {
            it.annotationClass.qualifiedName?.contains("RequiredFullSpace") == true
        } ?: true
        val openXrLib = java.io.File("/system/lib64/libopenxr_forwardloader.so").exists()

        val supports26In2d = (spatialClass != null && !requiresFullSpace && hasPerm)
        val summary = if (supports26In2d) {
            "PICO 26 关节手势已就绪（支持握拳松开全屏）"
        } else {
            "PICO OS 6 2D 空间窗口模式下系统限制 26 关节骨骼数据仅限 FullSpace 独占模式读取；" +
                "已启用 2D 眼动+捏合手势（双击视频捏合 / 悬浮全屏按钮 + 捏合左右快进后退 + 捏合上下调音量）"
        }

        capability = CapabilityReport(
            handPermissionGranted = hasPerm,
            spatialSdkPresent = spatialClass != null,
            openXrLoaderPresent = openXrLib,
            supports26JointIn2dPanel = supports26In2d,
            summary = summary,
        )
        Log.i(
            TAG,
            "PICO 2D hand probe: perm=$hasPerm spatialSdk=${spatialClass != null} " +
                "requiresFullSpace=$requiresFullSpace openXrLoader=$openXrLib supports26In2d=$supports26In2d"
        )
        return capability
    }

    fun onHandCurlSample(sample: FistReleaseDetector.HandCurlSample) {
        if (fistDetector.update(sample) == FistReleaseDetector.Event.FIST_RELEASE_TOGGLE) {
            Log.i(TAG, "Fist-release fullscreen gesture triggered")
            onFistReleaseFullscreen()
        }
    }

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
