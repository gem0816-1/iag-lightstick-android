package com.iag.lightstick

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.kyant.backdrop.Backdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun AppUpdateDialog(backdrop: Backdrop, visible: Boolean, onDismiss: () -> Unit) {
    if (!visible) return
    val context = LocalContext.current
    val colors = LocalAmColors.current
    val scope = rememberCoroutineScope()
    val source = remember { AppUpdateSource(BuildConfig.IAG_UPDATE_BASE_URL) }
    var update by remember { mutableStateOf<AppUpdate?>(null) }
    var announcements by remember { mutableStateOf(emptyList<String>()) }
    var readyFile by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("正在检查更新…") }

    fun openInstaller(file: File) {
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("IAG update", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            status = "请在系统界面确认安装。"
        } catch (_: Exception) {
            status = "无法打开系统安装界面，请重试。"
        }
    }

    val installSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val file = readyFile
        if (file?.isFile == true && context.packageManager.canRequestPackageInstalls()) openInstaller(file)
        else status = "允许此应用安装后，可继续安装。"
    }

    fun installFile(file: File) {
        if (context.packageManager.canRequestPackageInstalls()) {
            openInstaller(file)
        } else {
            try {
                status = "请允许此应用安装更新。"
                installSettings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } catch (_: Exception) {
                status = "系统暂时无法打开安装授权。"
            }
        }
    }

    LaunchedEffect(source) {
        try {
            when (val result = withContext(Dispatchers.IO) { source.checkForUpdate(BuildConfig.VERSION_CODE.toLong()) }) {
                AppUpdateCheck.NoStableRelease -> status = "暂无正式版"
                is AppUpdateCheck.Success -> {
                    update = result.update
                    announcements = result.announcements
                    status = result.update?.let { "可更新到 v${it.versionName}。" } ?: "已是最新版本。"
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            status = "检查更新失败，请关闭后重试。"
        } finally {
            busy = false
        }
    }

    AmMessageOverlay(visible, onDismiss) {
        AmMessageSurface(backdrop, "应用更新", Modifier.amMessageBounds()) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText("应用更新", style = TextStyle(color = colors.ink, fontSize = 22.sp))
                BasicText("当前版本 v${BuildConfig.VERSION_NAME}", style = TextStyle(color = colors.ink, fontSize = 14.sp))
                BasicText(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = TextStyle(color = colors.ink, fontSize = 14.sp))
                val next = update
                if (next != null) {
                    CloudAction(if (readyFile != null) "继续安装" else "下载并安装", !busy) {
                        if (busy) return@CloudAction
                        val existing = readyFile
                        if (existing?.isFile == true) {
                            installFile(existing)
                        } else {
                            busy = true
                            status = "正在下载…"
                            scope.launch {
                                try {
                                    val file = withContext(Dispatchers.IO) {
                                        source.download(next, File(context.cacheDir, "app-update"),
                                            { verifyApplicationUpdate(context, it, next) },
                                            { percentage ->
                                                ensureActive()
                                                if (percentage % 10 == 0) status = "正在下载 $percentage%"
                                            })
                                    }
                                    readyFile = file
                                    installFile(file)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    status = "下载或校验失败，请重试。"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }
                }
                if (announcements.isNotEmpty()) {
                    BasicText("更新公告", style = TextStyle(color = colors.ink, fontSize = 16.sp))
                    announcements.forEach { announcement ->
                        BasicText(announcement, style = TextStyle(color = colors.ink, fontSize = 14.sp))
                    }
                }
                CloudAction("关闭", true, onDismiss)
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun verifyApplicationUpdate(context: Context, file: File, update: AppUpdate) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val archive = requireNotNull(pm.getPackageArchiveInfo(file.path, flags))
    val version = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
    require(archive.packageName == context.packageName && version == update.versionCode &&
        version > BuildConfig.VERSION_CODE && archive.versionName == update.versionName)
    fun signatures(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    val expected = signatures(installed).orEmpty().map { it.toCharsString() }.toSet()
    val actual = signatures(archive).orEmpty().map { it.toCharsString() }.toSet()
    require(expected.isNotEmpty() && actual == expected)
}
