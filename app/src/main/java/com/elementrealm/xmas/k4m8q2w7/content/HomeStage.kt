package com.elementrealm.xmas.k4m8q2w7.content

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.LinearProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.ToggleableChip
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.SpatialViewAttachments
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import com.pico.spatial.ui.foundation.layout.offset
import com.pico.spatial.ui.foundation.layout.requiredDepth
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.elementrealm.xmas.k4m8q2w7.game.SpatialMagicEngine
import com.elementrealm.xmas.k4m8q2w7.game.SpellElement

@Composable
fun HomeStage() {
    val context = LocalContext.current
    val activity = remember(context) { findActivity(context) }
    val engine = remember { SpatialMagicEngine(context) }

    LaunchedEffect(Unit) {
        try {
            if (activity != null) {
                val perms = arrayOf(SpatialMagicEngine.HAND_PERMISSION, SpatialMagicEngine.SPATIAL_PERMISSION)
                val missing = perms.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
                if (missing.isNotEmpty()) ActivityCompat.requestPermissions(activity, missing, 1001)
            }
        } catch (_: Throwable) {}
        engine.startSpatialSense()
    }

    DisposableEffect(Unit) {
        onDispose { engine.stopAndDestroy() }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        SpatialView(
            modifier = Modifier
                .fillMaxSize()
                .requiredDepth(1400.dp)
                .pointerInput(Unit) {
                    detectSpatialTapGesture(
                        context = context,
                        targetedToEntity = TargetEntity.any(),
                    ) { tap ->
                        engine.onSpatialTap(tap.targetEntity)
                    }
                },
            initial = { content: SpatialViewContent, _: SpatialViewAttachments ->
                engine.attach(content)
            },
            update = { _, _ -> },
        )

        if (engine.panelCollapsed) {
            Box(
                modifier = Modifier
                    .graphicsLayer { translationX = 330f; translationY = -4620f; scaleX = 0.55f; scaleY = 0.55f }
                    .offset(z = (-340).dp),
            ) {
                PicoTheme {
                    Column(
                        modifier = Modifier
                            .width(236.dp)
                            .backgroundMaterial(enable = true, style = Material.Regular)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("🎄 ${engine.mood.label} · ${engine.senseSummaryShort()}", color = PicoTheme.colorScheme.labelPrimary, style = PicoTheme.typography.labelMedium)
                        Button(onClick = { engine.panelCollapsed = false }, modifier = Modifier.fillMaxWidth()) {
                            Text("展开空间法术台")
                        }
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .graphicsLayer { translationX = -175f; translationY = -4600f; scaleX = 0.5f; scaleY = 0.5f }
                    .offset(z = (-340).dp),
            ) {
                PicoTheme { TopBar(engine) }
            }
            Box(
                modifier = Modifier
                    .graphicsLayer { translationX = 255f; translationY = -4220f; scaleX = 0.48f; scaleY = 0.48f }
                    .offset(z = (-340).dp),
            ) {
                PicoTheme { SpellConsole(engine) }
            }
        }
    }
}

@Composable
private fun TopBar(engine: SpatialMagicEngine) {
    Column(
        modifier = Modifier
            .width(470.dp)
            .backgroundMaterial(enable = true, style = Material.Regular)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "🎄 圣诞空间：元素觉醒",
                color = PicoTheme.colorScheme.labelPrimary,
                style = PicoTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { engine.recenterToRealSpace() }) { Text("重锚定") }
            Button(onClick = { engine.panelCollapsed = true }) { Text("收起") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("积分 ${engine.score}", color = PicoTheme.colorScheme.labelPrimary, style = PicoTheme.typography.labelMedium)
            Text("净化 ${engine.purifiedCount}/3", color = PicoTheme.colorScheme.labelSecondary, style = PicoTheme.typography.bodySmall)
            Text("世界：${engine.mood.label}", color = PicoTheme.colorScheme.labelPrimary, style = PicoTheme.typography.bodySmall)
        }
        Text(
            text = engine.spaceStatus,
            color = PicoTheme.colorScheme.labelPrimary,
            style = PicoTheme.typography.labelMedium,
        )
        Text(
            text = engine.banner,
            color = PicoTheme.colorScheme.labelSecondary,
            style = PicoTheme.typography.bodySmall,
            softWrap = true,
        )
    }
}

@Composable
private fun SpellConsole(engine: SpatialMagicEngine) {
    Column(
        modifier = Modifier
            .width(246.dp)
            .backgroundMaterial(enable = true, style = Material.Regular)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text("✨ 真实空间法术台", color = PicoTheme.colorScheme.labelPrimary, style = PicoTheme.typography.titleMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ToggleableChip(
                label = { Text("🔥 火", softWrap = false, maxLines = 1) },
                isToggleOn = engine.selectedSpell == SpellElement.FIRE,
                onClick = { engine.selectSpell(SpellElement.FIRE) },
            )
            ToggleableChip(
                label = { Text("❄️ 冰", softWrap = false, maxLines = 1) },
                isToggleOn = engine.selectedSpell == SpellElement.ICE,
                onClick = { engine.selectSpell(SpellElement.ICE) },
            )
            ToggleableChip(
                label = { Text("🌌 星界", softWrap = false, maxLines = 1) },
                isToggleOn = engine.selectedSpell == SpellElement.ASTRAL,
                onClick = { engine.selectSpell(SpellElement.ASTRAL) },
            )
        }

        Button(onClick = { engine.castDemo(SpellElement.FIRE) }, modifier = Modifier.fillMaxWidth()) {
            Text("🔥 搓火球 · 激发")
        }
        Button(onClick = { engine.castDemo(SpellElement.ICE) }, modifier = Modifier.fillMaxWidth()) {
            Text("❄️ 搓冰球 · 激发")
        }
        Button(onClick = { engine.castSingularityDemo() }, modifier = Modifier.fillMaxWidth()) {
            Text("🌌 融合星界奇点", softWrap = false, maxLines = 1)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { engine.spawnNextWave() }, modifier = Modifier.weight(1f)) { Text("下一波", softWrap = false, maxLines = 1) }
            Button(onClick = { engine.resetToReality() }, modifier = Modifier.weight(1f)) { Text("恢复现实") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ToggleableChip(label = { Text("描边", softWrap = false, maxLines = 1) }, isToggleOn = engine.wireframeOn, onClick = { engine.toggleWireframe() })
            ToggleableChip(label = { Text("音效", softWrap = false, maxLines = 1) }, isToggleOn = engine.soundOn, onClick = { engine.toggleSound(!engine.soundOn) })
            ToggleableChip(label = { Text("BGM", softWrap = false, maxLines = 1) }, isToggleOn = engine.bgmOn, onClick = { engine.toggleBgm(!engine.bgmOn) })
        }

        LinearProgressIndicator(
            progress = { engine.fusionGlow.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = (if (engine.handTrackingActive) "🖐 手势追踪中" else "🖐 等待手部入镜（可点按钮演示）") + " · 左冰右火",
            color = PicoTheme.colorScheme.labelPrimary,
            style = PicoTheme.typography.labelMedium,
        )
        Text(
            text = engine.gestureText + "\n左冰右火：拇指食指捏合搓动蓄力，朝目标挥臂/甩腕松手即沿手臂运动方向激发，缓慢松开则沿前臂与食指指向发射；双手蓄力靠近融合后张开释放奇点。",
            color = PicoTheme.colorScheme.labelSecondary,
            style = PicoTheme.typography.bodySmall,
            softWrap = true,
        )
    }
}

private tailrec fun findActivity(context: Context): Activity? {
    return when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }
}
