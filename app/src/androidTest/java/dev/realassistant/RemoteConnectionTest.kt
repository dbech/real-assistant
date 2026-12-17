package dev.realassistant

import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.util.zip.ZipFile
import org.junit.Test

class RemoteConnectionTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun clientOnly() {
        val pkg = app.packageManager.getPackageInfo(app.packageName,
            PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS)
        val services = pkg.services.orEmpty().associateBy { it.name }
        check(services.size == 3)
        val oauthService = checkNotNull(services["dev.realassistant.mcp.OAuthSignInService"])
        check(!oauthService.exported)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            check(oauthService.foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        }
        val voiceService = checkNotNull(services["dev.realassistant.voice.VoiceSessionService"])
        check(!voiceService.exported && voiceService.foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        val a11yService = checkNotNull(services["dev.realassistant.device.AssistantAccessibilityService"])
        check(!a11yService.exported && a11yService.permission == Manifest.permission.BIND_ACCESSIBILITY_SERVICE)
        val forbidden = setOf(Manifest.permission.MANAGE_EXTERNAL_STORAGE,
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        check(pkg.requestedPermissions.orEmpty().none { it in forbidden })
        ZipFile(app.applicationInfo.sourceDir).use { apk ->
            check(apk.entries().asSequence().none { entry ->
                entry.name.startsWith("assets/t3/") || entry.name.startsWith("assets/agent/") ||
                    entry.name.substringAfterLast('/') in setOf("libnode.so", "libgit.so", "libpi.so", "preload.mjs")
            })
        }
    }
}
