package com.elementrealm.xmas.k4m8q2w7.game

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.PointLightComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PrimitiveSphereTopology
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.Resource
import com.pico.spatial.core.ecs.resource.SphereOption
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.plane.PlaneTrackingManager
import com.pico.spatial.sense.base.TrackingState
import com.pico.spatial.tracking.hand.HandJoint
import com.pico.spatial.tracking.hand.HandPose
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

enum class SpellElement(val label: String) {
    FIRE("烈焰火球"),
    ICE("霜寒冰球"),
    ASTRAL("星界奇点"),
}

enum class WorldMood(val label: String) {
    REAL("现实原貌"),
    FIRE("烈焰熔岩"),
    FROST("凛冬极光"),
    ASTRAL("星界黑洞"),
    CELEBRATION("圣诞星降"),
}

/**
 * 「圣诞空间：元素觉醒」主引擎。
 * 1) 所有法阵、晶簇、魔晶、雷暴、冲击环都锚定 PlaneTrackingManager / MeshTrackingManager 感知的真实物理平面与空间网格，
 *    沿真实表面法线方向生长，投射物与真实平面求交后落在真实接触点；未命中真实表面时不在半空留下悬空贴图。
 * 2) 释放方向严格由手臂运动矢量与手势/前臂朝向实时计算：挥臂/甩腕时以最近约 0.15s 手部运动位移速度方向为主导，
 *    缓慢松手时以食指指向与前臂指向为主导；蓄力全程显示沿该方向的实时轨迹点与真实落点环。
 */
class SpatialMagicEngine(private val context: Context) {
    companion object {
        const val TAG = "SpatialMagicEngine"
        @Volatile var activeInstance: SpatialMagicEngine? = null
        const val HAND_PERMISSION = "com.picovr.permission.HAND_TRACKING"
        const val SPATIAL_PERMISSION = "com.picovr.permission.SPATIAL_DATA"
    }

    var score by mutableIntStateOf(0)
        private set
    var purifiedCount by mutableIntStateOf(0)
        private set
    var wave by mutableIntStateOf(1)
        private set
    var mood by mutableStateOf(WorldMood.REAL)
        private set
    var selectedSpell by mutableStateOf(SpellElement.FIRE)
        private set
    var handTrackingActive by mutableStateOf(false)
        private set
    var gestureText by mutableStateOf("左冰右火：捏合蓄力，朝目标挥臂甩腕松手即沿运动方向发射")
        private set
    var banner by mutableStateOf("正在感知真实房间的地面、墙面与空间网格……所有特效将贴合真实表面生成")
        private set
    var spaceStatus by mutableStateOf("空间感知：等待权限与扫描")
        private set
    var panelCollapsed by mutableStateOf(false)
    var soundOn by mutableStateOf(true)
    var bgmOn by mutableStateOf(true)
    var wireframeOn by mutableStateOf(true)
    var fusionGlow by mutableStateOf(0f)
        private set

    private lateinit var appContext: Context
    lateinit var sound: SoundManager
        private set
    private var contentRef: SpatialViewContent? = null
    private var scope: CoroutineScope? = null
    private var disposed = false

    private val worldRoot = Entity()
    private val anchorDecorRoot = Entity()
    private val effectRoot = Entity()
    private val skyRoot = Entity()
    lateinit var space: PhysicalSpace
        private set

    private fun <T : Resource> T.gl(): T {
        toGlobal()
        return this
    }

    // 共享网格（全部 toGlobal 防止销毁子实体时连带关闭共享资源）
    private val smoothSphere by lazy { MeshResource.createSphere(SphereOption(1f).setTopology(PrimitiveSphereTopology.LATLON)).gl() }
    private val sphereMesh by lazy { MeshResource.createSphere(1f).gl() }
    private val boxMesh by lazy { MeshResource.createBox(Vector3(1f, 1f, 1f), 0.02f).gl() }
    private val coneMesh by lazy { MeshResource.createCone(1f, 1f).gl() }
    private val cylMesh by lazy { MeshResource.createCylinder(1f, 1f).gl() }
    private val torusThin by lazy { MeshResource.createTorus(1f, 0.984f).gl() }
    private val torusHair by lazy { MeshResource.createTorus(1f, 0.9982f).gl() }
    private val torusAccent by lazy { MeshResource.createTorus(1f, 0.955f).gl() }

    // 共享材质
    private val matFireCore by lazy { unlit("#FFF6DE") }
    private val matFireGlow by lazy { addMat("#E2380A") }
    private val matFireRing by lazy { addMat("#FFAA46") }
    private val matLava by lazy { unlitTrans("#FF4D14", 0.72f) }
    private val matFirePillar by lazy { pbrTrans("#FF5A1E", 0.88f, 0.35f) }

    private val matIceCore by lazy { unlit("#ECFEFF") }
    private val matIceGlow by lazy { addMat("#1898E8") }
    private val matIceRing by lazy { addMat("#8CF2FF") }
    private val matFrost by lazy { unlitTrans("#4DE3FF", 0.62f) }
    private val matIcePillar by lazy { pbrTrans("#7DEFFF", 0.82f, 0.12f) }

    private val matBlackCore by lazy { unlit("#040209") }
    private val matAstralGlow by lazy { addMat("#8E34FF") }
    private val matAstralRing by lazy { addMat("#E8B8FF") }
    private val matSmokeA by lazy { unlitTrans("#1E1038", 0.88f) }
    private val matSmokeB by lazy { unlitTrans("#4A2088", 0.78f) }
    private val matSkyNet by lazy { unlitTrans("#B45CFF", 0.34f) }
    private val matCloud by lazy { unlitTrans("#161024", 0.0f) }
    private val matBolt by lazy { addMat("#F0D8FF") }

    private val matGoldRing by lazy { addMat("#FFD166") }
    private val matGreenPbr by lazy { pbr("#1B7A43", 0.55f, 0.05f) }
    private val matTrunkPbr by lazy { pbr("#5C3620", 0.8f, 0f) }
    private val matTreeStar by lazy { addMat("#FFE066") }
    private val matRedGift by lazy { pbr("#C62828", 0.35f, 0.1f) }
    private val matCyanGift by lazy { pbr("#1E7EB8", 0.35f, 0.1f) }

    private val matAimFire by lazy { addMat("#FFB347") }
    private val matAimIce by lazy { addMat("#7CF2FF") }

    // 灯光（≤3 盏）
    private var dirLight: DirectionalLightComponent? = null
    private var handLight: PointLightComponent? = null
    private var handLightEnt: Entity? = null
    private var burstLight: PointLightComponent? = null
    private var burstLightEnt: Entity? = null
    private var burstLightTimer = 0f

    // 粒子池（6 种固定颜色各一组，避免运行时切换材质）
    private class ParticleSlot(val ent: ModelEntity, var active: Boolean, var vel: Vector3, var life: Float, var maxLife: Float, val gravity: Float)
    private val particlePool = ArrayList<ParticleSlot>()
    private val particleGroups = ArrayList<List<ParticleSlot>>()
    private var particleCursor = 0

    // 指尖球与手指光点
    private class HandOrb {
        val group = Entity()
        var core: ModelEntity? = null
        var halo: ModelEntity? = null
        var outer: ModelEntity? = null
        var ring1: ModelEntity? = null
        val arcSegs = ArrayList<ModelEntity>()
        val sparks = ArrayList<ModelEntity>()
        var coreMat: UnlitMaterial? = null
        var glowMat: UnlitMaterial? = null
        var outerMat: UnlitMaterial? = null
        var ringMat: UnlitMaterial? = null
        var arcMat: UnlitMaterial? = null
    }
    private val handOrbs = arrayOf(HandOrb(), HandOrb())
    private val fingerMarkers = ArrayList<ModelEntity>()
    private val fingerMats = ArrayList<UnlitMaterial>()

    // 轨迹预览与真实落点指示
    private val aimDotsFire = ArrayList<ModelEntity>()
    private val aimDotsIce = ArrayList<ModelEntity>()
    private val aimReticle = Entity()
    private var aimReticleMat: UnlitMaterial? = null

    // 真实表面锚定的常驻法阵
    private val floorCircleGroup = Entity()
    private val floorCircleInner = Entity()
    private val wallCircleGroup = Entity()
    private val wallCircleInner = Entity()
    private var wallCircleHasAnchor = false

    // 圣诞树（放在真实地面上）
    private val treeGroup = Entity()
    private var treeBasePos = Vector3.ZERO

    // 三颗锚定在真实表面的魔晶
    private val crystalRoots = arrayOf(Entity(), Entity(), Entity())
    private lateinit var crystalBodies: Array<ModelEntity>
    private val crystalGlows = arrayOfNulls<ModelEntity>(3)
    private val crystalCoreMats = arrayOfNulls<UnlitMaterial>(3)
    private val crystalGlowMats = arrayOfNulls<UnlitMaterial>(3)
    private val crystalSigilGroups = arrayOf(Entity(), Entity(), Entity())
    private val crystalWeak = BooleanArray(3) { true }
    private val crystalPos = arrayOf(Vector3.ZERO, Vector3.ZERO, Vector3.ZERO)
    private val crystalSurfNormal = arrayOf(Vector3(0f, 1f, 0f), Vector3(0f, 1f, 0f), Vector3(0f, 1f, 0f))
    private val crystalSurfPoint = arrayOf(Vector3.ZERO, Vector3.ZERO, Vector3.ZERO)
    private val crystalSurfLabel = arrayOf("真实地面", "真实墙面", "真实地面")
    private var crystalsBoundA11y = false
    private var lastAnchoredRealSurfaces = false

    // 投射物、平面命中特效、黑洞奇点
    private class Projectile(
        val el: SpellElement,
        val group: Entity,
        val core: ModelEntity,
        val halo: ModelEntity,
        val ring: ModelEntity,
        val vel: Vector3,
        val charge: Float,
        var age: Float = 0f,
        val targetCrystal: Int = -1,
    )

    private val projectiles = ArrayList<Projectile>()
    private class ImpactFx(val group: Entity, val el: SpellElement, var age: Float = 0f, val life: Float = 24f)
    private val impacts = ArrayList<ImpactFx>()

    private val singularityGroup = Entity()
    private val singularityCore: ModelEntity by lazy { ModelEntity(smoothSphere, matBlackCore) }
    private val singularityHalo: ModelEntity by lazy { ModelEntity(smoothSphere, matAstralGlow) }
    private val singularityPhoton: ModelEntity by lazy { ModelEntity(torusHair, matAstralRing) }
    private val smokeArms = ArrayList<ModelEntity>()
    private val orbitSparks = ArrayList<ModelEntity>()
    private val skyNetGroup = Entity()
    private val cloudEntities = ArrayList<ModelEntity>()
    private val boltSegs = ArrayList<ModelEntity>()
    private var singularityActive = false
    private var singularityAge = 0f
    private var singularityLife = 13f
    private var singularityCenter = Vector3.ZERO
    private var singularityRadius = 0.26f
    private var boltTimer = 0f
    private var thunderTimer = 0f

    private var hmdProvider: HMDTrackingProvider? = null
    private var handProvider: HandTrackingProvider? = null
    private var handPermRetry = 0f
    private var spatialRetryTimer = 0f
    private var hmdPos = Vector3(0f, 1.6f, 0f)
    private var hmdForward = Vector3(0f, 0f, -1f)
    private var elapsed = 0f
    private var lastTimeNs = 0L
    private var uiTimer = 0f
    private var moodHoldTimer = 0f
    private val random = Random(System.nanoTime())

    // 手势状态
    private val chargeVal = FloatArray(2)
    private val wasPinch = BooleanArray(2)
    private val pinchNow = BooleanArray(2)
    private val unpinchTimer = FloatArray(2)
    private val pinchHoldDur = FloatArray(2)
    private val chargeHandCooldown = FloatArray(2)
    private val lostHandTimer = FloatArray(2)
    private val prevPinchGap = FloatArray(2)
    private val prevPalmPos = arrayOfNulls<Vector3>(2)
    private val holdSmooth = arrayOfNulls<Vector3>(2)
    private val handChargePos = arrayOf(Vector3.ZERO, Vector3.ZERO)
    private val indexAim = arrayOf(Vector3(0f, 0f, -1f), Vector3(0f, 0f, -1f))
    private val swingVelSmooth = arrayOf(Vector3.ZERO, Vector3.ZERO)
    private val motionHistory = arrayOf(ArrayDeque<Pair<Float, Vector3>>(), ArrayDeque<Pair<Float, Vector3>>())
    private val fusionState = FusionState()
    private class FusionState {
        var active = false
        var charge = 0f
        var holdAfter = 0f
    }
    private var demoCastCount = 0

    init {
        activeInstance = this
        appContext = context.applicationContext
        space = PhysicalSpace(Entity())
    }

    // ==================== 基础工具 ====================
    private fun vscale(v: Vector3, k: Float) = v * k
    private fun lerp(a: Vector3, b: Vector3, t: Float) = Vector3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)
    private fun flatForward(v: Vector3): Vector3 {
        val f = Vector3(v.x, 0f, v.z)
        return if (f.length() > 0.05f) f.normalize() else Vector3(0f, 0f, -1f)
    }
    private fun cross3(a: Vector3, b: Vector3) = Vector3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    private fun quatAlignY(dir: Vector3): Quat {
        val d = if (dir.length() > 1e-5f) dir.normalize() else Vector3(0f, 1f, 0f)
        val angle = acos(d.y.coerceIn(-1f, 1f))
        var axis = cross3(Vector3(0f, 1f, 0f), d)
        if (axis.length() < 1e-4f) axis = Vector3(1f, 0f, 0f) else axis = axis.normalize()
        return Quat(axis, angle)
    }
    private fun axisAngle(x: Float, y: Float, z: Float, deg: Float) = Quat(Vector3(x, y, z), Math.toRadians(deg.toDouble()).toFloat())
    private fun distPointToSegment(p: Vector3, a: Vector3, b: Vector3): Float {
        val ab = b - a
        val l2 = Vector3.dot(ab, ab)
        if (l2 < 1e-6f) return (p - a).length()
        val t = (Vector3.dot(p - a, ab) / l2).coerceIn(0f, 1f)
        return (p - (a + ab * t)).length()
    }

    private fun pbr(hex: String, roughness: Float, metallic: Float) = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).gl().apply {
        setBaseColor(Color4.fromSRGBHex(hex))
        setRoughness(roughness)
        setMetallic(metallic)
    }
    private fun pbrTrans(hex: String, alpha: Float, roughness: Float = 0.2f) = PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).gl().apply {
        setBaseColor(Color4.fromSRGBHex(hex))
        setRoughness(roughness)
        setMetallic(0.12f)
        setOpacity(alpha)
        setCullingMode(MaterialCullingMode.NONE)
    }
    private fun addMat(hex: String) = UnlitMaterial.create(BlendingMode.ADD).gl().apply {
        setBaseColor(Color4.fromSRGBHex(hex))
        setCullingMode(MaterialCullingMode.NONE)
    }
    private fun unlit(hex: String) = UnlitMaterial.create(BlendingMode.OPAQUE).gl().apply {
        setBaseColor(Color4.fromSRGBHex(hex))
        setCullingMode(MaterialCullingMode.NONE)
    }
    private fun unlitTrans(hex: String, alpha: Float) = UnlitMaterial.create(BlendingMode.TRANSPARENT).gl().apply {
        setBaseColor(Color4.fromSRGBHex(hex))
        setOpacity(alpha)
        setCullingMode(MaterialCullingMode.NONE)
    }
    private fun prim(mesh: MeshResource, mat: Material, parent: Entity, pos: Vector3, scale: Vector3, q: Quat? = null): ModelEntity {
        val e = ModelEntity(mesh, mat)
        e.setParent(parent)
        val t = e.components[TransformComponent::class.java] ?: TransformComponent().also { e.components.set(it) }
        t.position = pos
        t.scaleVector = scale
        if (q != null) t.quaternion = q
        return e
    }
    private fun placeSegment(m: ModelEntity, a: Vector3, b: Vector3, thick: Float) {
        val d = b - a
        val len = d.length()
        if (len < 1e-5f) return
        val mid = Vector3((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f, (a.z + b.z) * 0.5f)
        m.components[TransformComponent::class.java]?.apply {
            position = mid
            quaternion = quatAlignY(d)
            scaleVector = Vector3(thick, len, thick)
        }
    }

    fun senseSummaryShort(): String = if (space.surfaces.isNotEmpty()) "真实平面${space.surfaces.size}个" else "透视基础锚定"

    // ==================== 生命周期 ====================
    fun attach(c: SpatialViewContent) {
        if (disposed) return
        activeInstance = this
        contentRef = c
        appContext = context.applicationContext
        sound = SoundManager(appContext)
        sound.soundEnabled = soundOn
        sound.toggleBgm(bgmOn)

        // 让 PhysicalSpace 使用同一个世界根节点做坐标转换
        space.stopAndDestroy()
        space = PhysicalSpace(worldRoot)

        worldRoot.components[TransformComponent::class.java]?.apply {
            position = Vector3.ZERO
            quaternion = Quat.identity()
            scaleVector = Vector3.ONE
        }
        c.addEntity(worldRoot)
        anchorDecorRoot.setParent(worldRoot)
        effectRoot.setParent(worldRoot)
        skyRoot.setParent(worldRoot)

        // 灯光
        val dir = Entity()
        dir.setParent(worldRoot)
        dir.components[TransformComponent::class.java]?.quaternion = axisAngle(1f, 0f, 0f, -52f) * axisAngle(0f, 1f, 0f, 22f)
        dirLight = DirectionalLightComponent(Color4(1f, 0.95f, 0.88f, 1f), 1800f, false).also { dir.components.set(it) }
        val hl = Entity(); hl.setParent(worldRoot)
        handLight = PointLightComponent(Color4(1f, 0.6f, 0.25f, 1f), 0f, 5f).also { hl.components.set(it) }
        handLightEnt = hl
        val bl = Entity(); bl.setParent(worldRoot)
        burstLight = PointLightComponent(Color4(1f, 0.55f, 0.3f, 1f), 0f, 9f).also { bl.components.set(it) }
        burstLightEnt = bl

        buildPersistentCircles()
        buildTree()
        buildCrystals()
        bindCrystalsAccessibilityOnce()
        buildParticlePools()
        buildHandOrbsAndAim()
        buildSingularityPool()
        placeAllAnchorsOnRealSurfaces(force = true)
        startTracking()
        startLoop()
        startSpatialSense()
        Log.i(TAG, "SpatialMagicEngine attached")
    }

    private fun buildPersistentCircles() {
        floorCircleGroup.setParent(anchorDecorRoot)
        floorCircleInner.setParent(floorCircleGroup)
        // 地面法阵：外环、中环、内环与 8 道符文辐条（局部 XZ 平面，组法线对齐真实表面法线）
        val rOut = 1.05f
        for (r in listOf(rOut, 0.88f, 0.46f)) {
            prim(torusThin, matGoldRing, floorCircleGroup, Vector3.ZERO, Vector3(r, r, r))
        }
        for (i in 0 until 8) {
            val a = i * Math.PI.toFloat() / 4f
            val p1 = Vector3(cos(a) * 0.52f, 0f, sin(a) * 0.52f)
            val p2 = Vector3(cos(a) * 0.84f, 0f, sin(a) * 0.84f)
            placeSegment(prim(boxMesh, matFireRing, floorCircleGroup, Vector3.ZERO, Vector3.ONE), p1, p2, 0.012f)
            val s = Vector3(cos(a + 0.22f) * 0.7f, 0f, sin(a + 0.22f) * 0.7f)
            prim(smoothSphere, matFireCore, floorCircleGroup, s, Vector3(0.016f, 0.016f, 0.016f))
        }
        for (r in listOf(0.66f, 0.58f)) {
            prim(torusHair, matIceRing, floorCircleInner, Vector3.ZERO, Vector3(r, r, r))
        }

        wallCircleGroup.setParent(anchorDecorRoot)
        wallCircleInner.setParent(wallCircleGroup)
        for (r in listOf(0.95f, 0.78f)) {
            prim(torusThin, matIceRing, wallCircleGroup, Vector3.ZERO, Vector3(r, r, r))
        }
        for (i in 0 until 12) {
            val a = i * Math.PI.toFloat() / 6f
            val p1 = Vector3(cos(a) * 0.8f, 0f, sin(a) * 0.8f)
            val p2 = Vector3(cos(a) * 0.93f, 0f, sin(a) * 0.93f)
            placeSegment(prim(boxMesh, matFireRing, wallCircleGroup, Vector3.ZERO, Vector3.ONE), p1, p2, 0.011f)
        }
        for (r in listOf(0.58f, 0.34f)) {
            prim(torusHair, matFireRing, wallCircleInner, Vector3.ZERO, Vector3(r, r, r))
        }
    }

    private fun buildTree() {
        treeGroup.setParent(anchorDecorRoot)
        prim(cylMesh, matTrunkPbr, treeGroup, Vector3(0f, 0.12f, 0f), Vector3(0.07f, 0.24f, 0.07f))
        val layers = listOf(Triple(0.36f, 0.42f, 0.36f), Triple(0.28f, 0.36f, 0.64f), Triple(0.2f, 0.32f, 0.88f))
        for (l in layers) {
            prim(coneMesh, matGreenPbr, treeGroup, Vector3(0f, l.third, 0f), Vector3(l.first, l.second, l.first))
        }
        prim(smoothSphere, matTreeStar, treeGroup, Vector3(0f, 1.1f, 0f), Vector3(0.06f, 0.06f, 0.06f))
        for (i in 0 until 8) {
            val a = i * 0.785f
            val m = if (i % 2 == 0) matRedGift else matFireRing
            prim(smoothSphere, m, treeGroup, Vector3(cos(a) * 0.24f, 0.42f + (i % 3) * 0.16f, sin(a) * 0.24f), Vector3(0.022f, 0.022f, 0.022f))
        }
    }

    private fun buildCrystals() {
        crystalBodies = Array(3) { i ->
            val root = crystalRoots[i]
            root.setParent(anchorDecorRoot)
            val baseHex = when (i) {
                0 -> "#FF6A26"
                1 -> "#52D9FF"
                else -> "#B35CFF"
            }
            val coreM = UnlitMaterial.create(BlendingMode.TRANSPARENT).gl().apply {
                setBaseColor(Color4.fromSRGBHex(baseHex))
                setOpacity(0.95f)
                setCullingMode(MaterialCullingMode.NONE)
            }
            val glowM = addMat(baseHex)
            crystalCoreMats[i] = coreM
            crystalGlowMats[i] = glowM
            // 晶体主体沿局部 +Y（即真实表面法线）生长，悬浮离面约 0.28m
            val body = ModelEntity(coneMesh, coreM)
            body.setParent(root)
            body.components[TransformComponent::class.java]?.apply {
                position = Vector3(0f, 0.09f, 0f)
                scaleVector = Vector3(0.15f, 0.3f, 0.15f)
            }
            prim(coneMesh, coreM, root, Vector3(0f, -0.12f, 0f), Vector3(0.15f, 0.24f, 0.15f), axisAngle(1f, 0f, 0f, 180f))
            for (s in 0 until 4) {
                val a = s * (Math.PI.toFloat() * 0.5f)
                prim(coneMesh, coreM, root, Vector3(cos(a) * 0.14f, 0f, sin(a) * 0.14f), Vector3(0.05f, 0.22f, 0.05f), Quat(Vector3(0f, 1f, 0f), a) * axisAngle(0f, 0f, 1f, -26f))
            }
            val glow = prim(smoothSphere, glowM, crystalRoots[i], Vector3.ZERO, Vector3(0.2f, 0.24f, 0.2f))
            glow.enabled = false // 保留发光由环与粒子承担，避免大面积过曝
            crystalGlows[i] = glow
            // 魔晶周围的悬浮光环绕成法阵小圈
            prim(torusThin, matGoldRing, crystalRoots[i], Vector3.ZERO, Vector3(0.24f, 0.24f, 0.24f)).apply {
                components[TransformComponent::class.java]?.quaternion = axisAngle(1f, 0f, 0f, 28f)
            }
            // 贴在真实表面上的底座光环（局部 y 抵消悬浮高度，紧贴平面）
            val sig = crystalSigilGroups[i]
            sig.setParent(crystalRoots[i])
            prim(torusThin, if (i == 1) matIceRing else if (i == 0) matFireRing else matAstralRing, sig, Vector3.ZERO, Vector3(0.3f, 0.3f, 0.3f))
            prim(torusHair, matGoldRing, sig, Vector3.ZERO, Vector3(0.38f, 0.38f, 0.38f))
            body
        }
    }

    private val particleMats = ArrayList<UnlitMaterial>()

    private fun buildParticlePools() {
        val hexes = listOf("#FF6A2B", "#FFC46B", "#45D8FF", "#D8FBFF", "#B868FF", "#FFE680")
        for (h in hexes) particleMats.add(unlitTrans(h, 0.9f))
        particlePool.clear()
        particleGroups.clear()
        for (g in 0 until 6) {
            val groupList = ArrayList<ParticleSlot>()
            for (i in 0 until 25) {
                val m = prim(sphereMesh, particleMats[g], effectRoot, Vector3.ZERO, Vector3(0.01f, 0.01f, 0.01f))
                m.enabled = false
                val slot = ParticleSlot(m, false, Vector3.ZERO, 0f, 1f, -1.2f)
                groupList.add(slot)
                particlePool.add(slot)
            }
            particleGroups.add(groupList)
        }
    }

    private fun spawnParticle(matIdx: Int, pos: Vector3, vel: Vector3, life: Float, size: Float, gravity: Float = 0f) {
        if (particleGroups.isEmpty()) return
        val group = particleGroups[matIdx.coerceIn(0, particleGroups.size - 1)]
        for (tries in 0 until group.size) {
            val idx = (particleCursor + tries) % group.size
            val s = group[idx]
            if (!s.active) {
                particleCursor = idx + 1
                s.active = true
                s.life = life
                s.maxLife = life
                s.vel = vel
                s.ent.enabled = true
                s.ent.components[TransformComponent::class.java]?.apply {
                    position = pos
                    scaleVector = Vector3(size, size, size)
                }
                return
            }
        }
    }

    private fun burstParticles(center: Vector3, element: SpellElement, count: Int, speed: Float, size: Float = 0.028f) {
        val baseMat = when (element) {
            SpellElement.FIRE -> 0
            SpellElement.ICE -> 2
            SpellElement.ASTRAL -> 4
        }
        for (i in 0 until count) {
            val dir = Vector3(random.nextFloat() - 0.5f, random.nextFloat() - 0.35f, random.nextFloat() - 0.5f).normalize()
            val sp = speed * (0.35f + random.nextFloat() * 0.85f)
            spawnParticle((baseMat + (if (i % 3 == 0) 1 else 0)) % 6, center, dir * sp, 0.6f + random.nextFloat() * 0.8f, size * (0.7f + random.nextFloat() * 0.6f), -1.2f)
        }
    }

    private fun buildHandOrbsAndAim() {
        fingerMats.add(addMat("#5CEBFF"))
        fingerMats.add(addMat("#FFC15E"))
        for (hi in 0..1) {
            val h = handOrbs[hi]
            h.group.setParent(effectRoot)
            h.coreMat = unlit(if (hi == 0) "#ECFEFF" else "#FFF4DC")
            h.glowMat = addMat(if (hi == 0) "#0E5CD8" else "#C41E06")
            h.outerMat = unlitTrans(if (hi == 0) "#2896FF" else "#FF3810", 0.14f)
            h.ringMat = addMat(if (hi == 0) "#8CE8FF" else "#FFB46A")
            h.arcMat = addMat(if (hi == 0) "#62B8FF" else "#FF8E2E")
            h.core = prim(smoothSphere, h.coreMat!!, h.group, Vector3.ZERO, Vector3(0.03f, 0.03f, 0.03f))
            h.halo = prim(smoothSphere, h.glowMat!!, h.group, Vector3.ZERO, Vector3(0.06f, 0.06f, 0.06f))
            h.outer = prim(smoothSphere, h.outerMat!!, h.group, Vector3.ZERO, Vector3(0.09f, 0.09f, 0.09f))
            h.ring1 = ModelEntity(torusHair, h.ringMat!!).also { e ->
                e.setParent(h.group)
                e.components[TransformComponent::class.java]?.scaleVector = Vector3(0.06f, 0.06f, 0.06f)
            }
            for (a in 0 until 4) h.arcSegs.add(prim(boxMesh, h.arcMat!!, h.group, Vector3.ZERO, Vector3(0.004f, 0.03f, 0.004f)))
            for (s in 0 until 4) h.sparks.add(prim(sphereMesh, h.ringMat!!, h.group, Vector3.ZERO, Vector3(0.01f, 0.01f, 0.01f)))
            h.group.enabled = false
            for (k in 0 until 5) {
                val fm = prim(sphereMesh, fingerMats[hi], effectRoot, Vector3.ZERO, Vector3(0.01f, 0.01f, 0.01f))
                fm.enabled = false
                fingerMarkers.add(fm)
            }
        }
        for (i in 0 until 10) {
            val df = prim(smoothSphere, matAimFire, effectRoot, Vector3.ZERO, Vector3(0.011f, 0.011f, 0.011f))
            df.enabled = false
            aimDotsFire.add(df)
            val di = prim(smoothSphere, matAimIce, effectRoot, Vector3.ZERO, Vector3(0.011f, 0.011f, 0.011f))
            di.enabled = false
            aimDotsIce.add(di)
        }
        aimReticle.setParent(effectRoot)
        aimReticleMat = matAimIce
        prim(torusThin, aimReticleMat!!, aimReticle, Vector3.ZERO, Vector3(0.16f, 0.16f, 0.16f))
        prim(torusHair, matGoldRing, aimReticle, Vector3.ZERO, Vector3(0.22f, 0.22f, 0.22f))
        aimReticle.enabled = false
    }

    private fun buildSingularityPool() {
        singularityGroup.setParent(skyRoot)
        singularityCore.setParent(singularityGroup)
        singularityHalo.setParent(singularityGroup)
        singularityPhoton.setParent(singularityGroup)
        for (i in 0 until 60) smokeArms.add(prim(boxMesh, if (i % 2 == 0) matSmokeA else matSmokeB, singularityGroup, Vector3.ZERO, Vector3(0.1f, 0.05f, 0.05f)))
        for (i in 0 until 24) orbitSparks.add(prim(sphereMesh, matAstralRing, singularityGroup, Vector3.ZERO, Vector3(0.02f, 0.02f, 0.02f)))
        singularityGroup.enabled = false

        skyNetGroup.setParent(skyRoot)
        // 经纬天网：纤细发线圆环，呈现紫色天幕经纬异变
        for (r in listOf(2.6f, 3.1f, 3.6f)) {
            prim(torusHair, matSkyNet, skyNetGroup, Vector3(0f, 1.4f, 0f), Vector3(r, r, r)).apply {
                components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 0f, 1f, 62f)
            }
        }
        for (r in listOf(2.9f, 3.4f)) {
            prim(torusHair, matSkyNet, skyNetGroup, Vector3(0f, 1.4f, 0f), Vector3(r, r, r)).apply {
                components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 0f, 1f, -58f)
            }
        }
        skyNetGroup.enabled = false

        for (i in 0 until 14) {
            val c = prim(smoothSphere, matCloud, skyRoot, Vector3.ZERO, Vector3(0.7f, 0.24f, 0.7f))
            c.enabled = false
            cloudEntities.add(c)
        }
        for (i in 0 until 26) {
            val b = prim(boxMesh, matBolt, skyRoot, Vector3.ZERO, Vector3(0.01f, 0.2f, 0.01f))
            b.enabled = false
            boltSegs.add(b)
        }
    }

    private fun startTracking() {
        try {
            if (appContext.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
                handProvider = HandTrackingProvider().apply { start() }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "hand tracking start failed", t)
        }
        try {
            hmdProvider = HMDTrackingProvider().apply { start() }
        } catch (t: Throwable) {
            Log.w(TAG, "hmd tracking start failed", t)
        }
    }

    fun startSpatialSense() {
        if (disposed || space.trackingStarted) return
        if (appContext.checkSelfPermission(SPATIAL_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            val s = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main).also {
                scope = it
            }
            space.start(s)
        }
    }

    private fun startLoop() {
        val s = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main).also { scope = it }
        s.launch {
            while (isActive && !disposed) {
                val now = System.nanoTime()
                val dt = if (lastTimeNs == 0L) 0.016f else ((now - lastTimeNs) / 1_000_000_000f).coerceIn(0.004f, 0.1f)
                lastTimeNs = now
                try {
                    tick(dt)
                } catch (t: Throwable) {
                    Log.e(TAG, "tick error", t)
                }
                delay(12L)
            }
        }
    }

    fun stopAndDestroy() {
        if (disposed) return
        if (activeInstance === this) activeInstance = null
        disposed = true
        try { scope?.cancel() } catch (_: Throwable) {}
        try { handProvider?.stop() } catch (_: Throwable) {}
        try { hmdProvider?.stop() } catch (_: Throwable) {}
        handProvider = null
        hmdProvider = null
        try { space.stopAndDestroy() } catch (_: Throwable) {}
        try { sound.release() } catch (_: Throwable) {}
        try { worldRoot.destroy() } catch (_: Throwable) {}
    }

    // ==================== 真实空间锚定 ====================
    fun recenterToRealSpace() {
        placeAllAnchorsOnRealSurfaces(force = true)
        banner = "已按当前真实空间重新锚定：法阵贴合地面/墙面，魔晶固定在真实平面"
    }

    private fun placeAllAnchorsOnRealSurfaces(force: Boolean) {
        val fwd = flatForward(hmdForward)
        val hasRealPlanes = space.surfaces.isNotEmpty()
        // 1) 地面法阵贴合真实地面
        val floorSurf = space.surfaces.filter { it.kind == SurfaceKind.FLOOR }.maxByOrNull { it.area }
        val floorPointGuess = hmdPos + fwd * 1.9f
        if (floorSurf != null) {
            val p = floorSurf.clampPointOnSurface(Vector3(floorPointGuess.x, floorSurf.center.y, floorPointGuess.z), margin = 0.55f, lift = 0.016f)
            floorCircleGroup.components[TransformComponent::class.java]?.apply {
                position = p
                quaternion = quatAlignY(floorSurf.normal)
            }
            val r = (floorSurf.maxRadiusInside(p) * 0.95f).coerceIn(0.45f, 1.15f)
            floorCircleGroup.components[TransformComponent::class.java]?.scaleVector = Vector3(r, 1f, r)
            // 圣诞树放在地面法阵侧旁真实地面上
            val right = Vector3(-fwd.z, 0f, fwd.x)
            val treeGuess = p + right * (r + 0.75f) - fwd * 0.2f
            val tp = floorSurf.clampPointOnSurface(Vector3(treeGuess.x, floorSurf.center.y, treeGuess.z), margin = 0.35f, lift = 0f)
            treeBasePos = tp
            treeGroup.components[TransformComponent::class.java]?.apply {
                position = tp
                quaternion = quatAlignY(floorSurf.normal)
            }
        } else {
            val fy = space.floorY
            floorCircleGroup.components[TransformComponent::class.java]?.apply {
                position = Vector3(floorPointGuess.x, fy + 0.016f, floorPointGuess.z)
                quaternion = Quat.identity()
                scaleVector = Vector3(1f, 1f, 1f)
            }
            val right = Vector3(-fwd.z, 0f, fwd.x)
            treeBasePos = Vector3(floorPointGuess.x + right.x * 1.7f, fy, floorPointGuess.z + right.z * 1.7f)
            treeGroup.components[TransformComponent::class.java]?.apply {
                position = treeBasePos
                quaternion = Quat.identity()
            }
        }

        // 2) 墙面法阵贴合真实墙面（优先视线正前方面积足够的 WALL）
        val bestWall = findFrontWall()
        if (bestWall != null) {
            wallCircleHasAnchor = true
            val wallTarget = Vector3(bestWall.center.x, maxOf(bestWall.center.y, space.floorY + 1.25f), bestWall.center.z)
            val p = bestWall.clampPointOnSurface(wallTarget, margin = 0.5f, lift = 0.02f)
            val r = bestWall.maxRadiusInside(p).coerceIn(0.35f, 0.95f)
            wallCircleGroup.enabled = true
            wallCircleGroup.components[TransformComponent::class.java]?.apply {
                position = p
                quaternion = quatAlignY(bestWall.normal)
                scaleVector = Vector3(r, r, r)
            }
        } else {
            wallCircleGroup.enabled = false
        }

        // 3) 三颗魔晶分别锚定在真实地面、真实墙面、桌面或另一处真实平面
        val leftF = Vector3(fwd.x * 0.88f - fwd.z * (-0.47f), 0f, fwd.z * 0.88f + fwd.x * (-0.47f)).normalize()
        val rightF = Vector3(fwd.x * 0.88f - fwd.z * 0.47f, 0f, fwd.z * 0.88f + fwd.x * 0.47f).normalize()

        // 晶 0：赤焰魔核 -> 真实地面
        val s0 = floorSurf
        val base0 = s0?.let { it.clampPointOnSurface(Vector3(hmdPos.x + leftF.x * 2.1f, it.center.y, hmdPos.z + leftF.z * 2.1f), margin = 0.4f, lift = 0f) }
            ?: Vector3(hmdPos.x + leftF.x * 2.1f, space.floorY, hmdPos.z + leftF.z * 2.1f)
        val n0 = s0?.normal ?: Vector3(0f, 1f, 0f)
        applyCrystalAnchor(0, base0, n0, 0.34f, s0?.label ?: "真实地面")

        // 晶 1：极寒霜核 -> 真实墙面（贴在墙面法线前方，底座光环贴墙）
        val wallSurf = bestWall ?: space.surfaces.filter { it.kind == SurfaceKind.WALL }.firstOrNull()
        if (wallSurf != null) {
            val wallPt = wallSurf.clampPointOnSurface(Vector3(wallSurf.center.x, space.floorY + 1.28f, wallSurf.center.z), margin = 0.35f, lift = 0f)
            applyCrystalAnchor(1, wallPt, wallSurf.normal, 0.28f, wallSurf.label)
        } else {
            val guess = Vector3(hmdPos.x + fwd.x * 3.0f, space.floorY + 1.3f, hmdPos.z + fwd.z * 3.0f)
            applyCrystalAnchor(1, guess, (hmdPos - guess).normalize(), 0f, "前方空间")
        }

        // 晶 2：星界棱镜 -> 优先桌面/台面，其次地面另一侧
        val tableSurf = space.surfaces.filter { it.kind == SurfaceKind.ELEVATED }.minByOrNull { abs((it.center - hmdPos).length() - 2.0f) }
        if (tableSurf != null) {
            val base2 = tableSurf.clampPointOnSurface(tableSurf.center, margin = 0.25f, lift = 0f)
            applyCrystalAnchor(2, base2, tableSurf.normal, 0.28f, tableSurf.label)
        } else if (s0 != null) {
            val base2 = s0.clampPointOnSurface(Vector3(hmdPos.x + rightF.x * 2.5f, s0.center.y, hmdPos.z + rightF.z * 2.5f), margin = 0.4f, lift = 0f)
            applyCrystalAnchor(2, base2, s0.normal, 0.3f, s0.label)
        } else {
            applyCrystalAnchor(2, Vector3(hmdPos.x + rightF.x * 2.4f, space.floorY, hmdPos.z + rightF.z * 2.4f), Vector3(0f, 1f, 0f), 0.3f, "真实地面")
        }
        lastAnchoredRealSurfaces = hasRealPlanes
    }

    private fun findFrontWall(): PhysicalSurface? {
        val fwd = flatForward(hmdForward)
        var best: PhysicalSurface? = null
        var bestScore = -999f
        for (s in space.surfaces) {
            if (s.kind != SurfaceKind.WALL) continue
            val to = s.center - hmdPos
            val dist = to.length()
            if (dist < 1.1f || dist > 9f) continue
            val align = Vector3.dot(to.normalize(), fwd)
            if (align < 0.35f) continue
            val score = align * 3f + s.area * 0.2f - abs(dist - 3.2f) * 0.25f
            if (score > bestScore) {
                bestScore = score
                best = s
            }
        }
        return best
    }

    private fun applyCrystalAnchor(i: Int, surfPoint: Vector3, normal: Vector3, hover: Float, label: String) {
        crystalSurfPoint[i] = surfPoint
        crystalSurfNormal[i] = normal
        crystalSurfLabel[i] = label
        val pos = surfPoint + normal * hover
        crystalPos[i] = pos
        crystalRoots[i].components[TransformComponent::class.java]?.apply {
            position = pos
            quaternion = quatAlignY(normal)
            scaleVector = Vector3.ONE
        }
        // 底座贴面光环抵消局部悬浮高度，紧贴真实表面
        crystalSigilGroups[i].components[TransformComponent::class.java]?.position = Vector3(0f, -hover + 0.014f, 0f)
    }

    // ==================== 主循环 ====================
    private fun tick(dt: Float) {
        elapsed += dt
        uiTimer += dt
        try {
            val hd = hmdProvider?.latestData
            if (hd != null) {
                hmdPos = worldRoot.convertPositionFrom(hd.hmdPose.position, null)
                hmdForward = hd.hmdPose.rotation.rotateVector(Vector3(0f, 0f, -1f)).normalize()
            }
        } catch (_: Throwable) {}

        // 权限与空间追踪自动恢复
        spatialRetryTimer += dt
        if (spatialRetryTimer > 1.6f) {
            spatialRetryTimer = 0f
            if (appContext.checkSelfPermission(SPATIAL_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
                if (!space.trackingStarted) startSpatialSense()
                else if (PlaneTrackingManager.state != TrackingState.RUNNING) {
                    try { PlaneTrackingManager.start() } catch (_: Throwable) {}
                }
            }
        }

        // 真实平面从空变为有数据时自动贴合一次
        if (!lastAnchoredRealSurfaces && space.surfaces.isNotEmpty()) {
            placeAllAnchorsOnRealSurfaces(force = true)
        }
        space.overlayBoost = if (singularityActive) 1f else if (mood != WorldMood.REAL) 0.35f else 0f
        space.wireframeOn = wireframeOn
        space.tick(dt, hmdPos)

        uiTimer += 0f
        if (uiTimer > 0.6f) {
            uiTimer = 0f
            updateSpaceStatus()
        }

        floorCircleInner.components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 1f, 0f, (elapsed * 24f) % 360f)
        wallCircleInner.components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 1f, 0f, (-elapsed * 32f) % 360f)
        for (i in 0..2) {
            val s = 1f + sin(elapsed * 3f + i * 1.7f) * 0.06f
            crystalBodies[i].components[TransformComponent::class.java]?.apply {
                scaleVector = if (crystalWeak[i]) Vector3(s, s, s) else Vector3(s * 0.8f, s * 0.8f, s * 0.8f)
            }
            crystalSigilGroups[i].components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 1f, 0f, ((elapsed * (20f + i * 8f)) % 360f))
        }

        updateHandGestures(dt)
        updateProjectiles(dt)
        updateImpacts(dt)
        updateParticles(dt)
        updateSingularity(dt)

        moodHoldTimer -= dt
        if (moodHoldTimer <= 0f && mood != WorldMood.REAL && !singularityActive) {
            mood = if (impacts.any { it.el == SpellElement.FIRE }) WorldMood.FIRE else if (impacts.any { it.el == SpellElement.ICE }) WorldMood.FROST else WorldMood.REAL
            if (mood == WorldMood.REAL && impacts.isEmpty()) mood = WorldMood.REAL
            if (impacts.isEmpty()) moodHoldTimer = 0f else moodHoldTimer = 8f
        }

        burstLightTimer -= dt
        if (burstLightTimer <= 0f) burstLight?.intensity = 0f
    }

    private fun updateSpaceStatus() {
        val s = space.surfaces
        if (s.isNotEmpty()) {
            val floors = s.count { it.kind == SurfaceKind.FLOOR }
            val walls = s.count { it.kind == SurfaceKind.WALL }
            val elev = s.count { it.kind == SurfaceKind.ELEVATED }
            spaceStatus = "空间贴合：真实平面 ${s.size} 个（地面$floors·墙面$walls·台面$elev）· 高度基准 ${"%.2f".format(space.floorY)}m"
        } else if (space.trackingStarted) {
            spaceStatus = "空间贴合：感知运行中，暂未返回平面（特效按透视地面回退）"
        } else {
            spaceStatus = "空间感知：未启动或缺少 SPATIAL_DATA 权限（透视回退模式）"
        }
    }

    // ==================== 手势与手臂运动方向计算 ====================
    private fun jointWorld(pose: HandPose, idx: HandJoint.Index): Vector3 {
        return try {
            worldRoot.convertPositionFrom(pose[idx].position, null)
        } catch (_: Throwable) {
            Vector3(0f, -10f, 0f)
        }
    }

    private data class ReleaseVector(val dir: Vector3, val handSpeed: Float, val mode: String, val forearmDir: Vector3, val fingerDir: Vector3)

    /** 核心方向判定：结合手部运动历史位移矢量 + 前臂方向 + 食指方向，绝不固定朝前。 */
    private fun computeReleaseVector(hi: Int, hmdF: Vector3): ReleaseVector {
        val p = handChargePos[hi]
        val wDir = if (handIndexFingerDir[hi].length() > 0.01f) handIndexFingerDir[hi] else Vector3(0f, 0f, -1f)
        val fDir = if (handForearmDir[hi].length() > 0.01f) handForearmDir[hi] else wDir
        val sv = swingVelSmooth[hi]
        val speed = sv.length()
        val dir: Vector3
        val mode: String
        if (speed >= 1.05f) {
            val moveDir = sv.normalize()
            dir = (moveDir * 0.74f + wDir * 0.16f + fDir * 0.10f).normalize()
            mode = "挥臂运动方向"
        } else {
            dir = (wDir * 0.56f + fDir * 0.38f + hmdF * 0.06f).normalize()
            mode = "手势手臂朝向"
        }
        val safeDir = Vector3(dir.x, dir.y.coerceIn(-0.85f, 0.9f), dir.z)
        return ReleaseVector(if (safeDir.length() > 1e-4f) safeDir.normalize() else hmdF, speed, mode, fDir, wDir)
    }

    private val handIndexFingerDir = arrayOf(Vector3(0f, 0f, -1f), Vector3(0f, 0f, -1f))
    private val handForearmDir = arrayOf(Vector3(0f, 0f, -1f), Vector3(0f, 0f, -1f))

    private fun updateHandGestures(dt: Float) {
        val hp = handProvider
        if (hp == null) {
            handTrackingActive = false
            handPermRetry += dt
            if (handPermRetry > 1.5f) {
                handPermRetry = 0f
                if (appContext.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
                    try { handProvider = HandTrackingProvider().apply { start() } } catch (_: Throwable) {}
                }
            }
            for (i in 0 until 10) fingerMarkers.getOrNull(i)?.enabled = false
            for (h in handOrbs) h.group.enabled = false
            aimReticle.enabled = false
            for (d in aimDotsFire) d.enabled = false
            for (d in aimDotsIce) d.enabled = false
            handLight?.intensity = 0f
            return
        }
        val data = try { hp.latestData } catch (_: Throwable) { null }
        val poses = arrayOf(data?.left, data?.right)
        val pinches = arrayOf(data?.leftPinch, data?.rightPinch)
        var anyHand = false
        var previewDone = false

        for (hi in 0..1) {
            chargeHandCooldown[hi] = max(0f, chargeHandCooldown[hi] - dt)
            val pose = poses[hi]
            if (pose == null) {
                for (k in 0 until 5) fingerMarkers.getOrNull(hi * 5 + k)?.enabled = false
                prevPalmPos[hi] = null
                holdSmooth[hi] = null
                motionHistory[hi].clear()
                swingVelSmooth[hi] = Vector3.ZERO
                lostHandTimer[hi] += dt
                if (chargeVal[hi] > 0.12f && lostHandTimer[hi] < 0.28f) {
                    updateOrbVisual(handOrbs[hi], handChargePos[hi], chargeVal[hi], currentGestureElement(hi), true)
                } else {
                    chargeVal[hi] = max(0f, chargeVal[hi] - dt * 1.2f)
                    updateOrbVisual(handOrbs[hi], handChargePos[hi], chargeVal[hi], currentGestureElement(hi), chargeVal[hi] > 0.02f)
                }
                wasPinch[hi] = false
                pinchNow[hi] = false
                prevPalmPos[hi] = null
                continue
            }
            lostHandTimer[hi] = 0f
            anyHand = true
            val thumb = jointWorld(pose, HandJoint.Index.THUMB_TIP)
            val index = jointWorld(pose, HandJoint.Index.INDEX_TIP)
            val palm = jointWorld(pose, HandJoint.Index.PALM)
            val wrist = jointWorld(pose, HandJoint.Index.WRIST)
            prevPalmPos[hi] = palm
            val midTip = jointWorld(pose, HandJoint.Index.MIDDLE_TIP)
            val ringTip = jointWorld(pose, HandJoint.Index.RING_TIP)
            val litTip = jointWorld(pose, HandJoint.Index.LITTLE_TIP)
            val tips = arrayOf(thumb, index, midTip, ringTip, litTip)

            // 手掌运动历史窗口（0.22s），用于甩臂/推掌时的真实位移速度方向
            val hist = motionHistory[hi]
            hist.addLast(Pair(elapsed, palm))
            while (hist.size > 2 && elapsed - hist.first().first > 0.22f) hist.removeFirst()
            var oldSample = hist.first()
            for (entry in hist) {
                if (elapsed - entry.first >= 0.1f) { oldSample = entry; break }
            }
            val dtWin = (elapsed - oldSample.first).coerceAtLeast(0.04f)
            val instDelta = palm - oldSample.second
            val swingVelRaw = instDelta / dtWin
            val alpha = (1f - exp(-dt * 16f)).coerceIn(0.1f, 1f)
            swingVelSmooth[hi] = lerp(swingVelSmooth[hi], swingVelRaw, alpha)

            val indexDir = (index - palm).let { if (it.length() > 0.02f) it.normalize() else hmdForward }
            val forearmDir = (palm - wrist).let { if (it.length() > 0.02f) it.normalize() else indexDir }
            handIndexFingerDir[hi] = indexDir
            handForearmDir[hi] = forearmDir

            val pinchData = pinches[hi]?.let { if (it.isReady) it.pinchValue else 0f } ?: 0f
            val d = (thumb - index).length()
            val distPinch = ((0.048f - d) / 0.028f).coerceIn(0f, 1f)
            val strength = max(pinchData, distPinch)
            if (strength >= 0.56f) {
                pinchNow[hi] = true
                unpinchTimer[hi] = 0f
            } else if (strength < 0.44f) {
                unpinchTimer[hi] += dt
                if (unpinchTimer[hi] >= 0.11f) pinchNow[hi] = false
            }
            val pinching = pinchNow[hi]
            if (pinching) pinchHoldDur[hi] += dt else pinchHoldDur[hi] = 0f

            val targetHold = index + indexDir * 0.05f + Vector3(0f, 0.026f, 0f)
            val sm = holdSmooth[hi]
            val holdPoint = if (sm == null) targetHold else lerp(sm, targetHold, (1f - exp(-dt * 20f)).coerceIn(0.1f, 1f))
            holdSmooth[hi] = holdPoint
            handChargePos[hi] = holdPoint

            for (k in 0..4) {
                val mk = fingerMarkers.getOrNull(hi * 5 + k) ?: continue
                mk.enabled = true
                mk.components[TransformComponent::class.java]?.apply {
                    position = tips[k]
                    val s = if (k < 2 && pinching) 0.014f else 0.008f
                    scaleVector = Vector3(s, s, s)
                }
            }
            val gapRate = if (prevPinchGap[hi] > 0f) abs(d - prevPinchGap[hi]) / dt.coerceAtLeast(0.016f) else 0f
            prevPinchGap[hi] = d

            if (pinching && chargeHandCooldown[hi] <= 0f) {
                if (!wasPinch[hi] && chargeVal[hi] < 0.06f) {
                    sound.play(SoundManager.CHARGE, pan = ((holdPoint.x - hmdPos.x) * 1.5f).coerceIn(-1f, 1f), volume = 0.4f)
                }
                val rubBoost = (gapRate * 1.1f + swingVelSmooth[hi].length() * 0.2f).coerceIn(0f, 1.5f)
                chargeVal[hi] = min(1f, chargeVal[hi] + dt * (0.34f + rubBoost * 0.85f))
                if (chargeVal[hi] > 0.2f && random.nextFloat() < 0.4f) {
                    val el = currentGestureElement(hi)
                    spawnParticle(if (el == SpellElement.FIRE) 0 else 2,
                        holdPoint + Vector3(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f) * 0.1f,
                        Vector3(0f, 0.22f, 0f), 0.3f, 0.008f)
                }
            } else {
                val releasedPinch = wasPinch[hi] && !pinching
                if (releasedPinch && chargeVal[hi] >= 0.12f && !fusionState.active) {
                    launchFromHand(hi)
                } else if (chargeVal[hi] >= 0.28f && chargeHandCooldown[hi] <= 0f && pinchHoldDur[hi] > 0.16f) {
                    // 前推激发也使用手臂实际前推运动方向
                    val fwdPush = Vector3.dot(swingVelSmooth[hi], indexDir)
                    if (fwdPush > 1.35f) {
                        launchFromHand(hi)
                    }
                }
                if (!pinching || chargeHandCooldown[hi] > 0f) chargeVal[hi] = max(0f, chargeVal[hi] - dt * 0.9f)
            }
            wasPinch[hi] = pinching
            updateOrbVisual(handOrbs[hi], holdPoint, chargeVal[hi], currentGestureElement(hi), chargeVal[hi] > 0.02f)

            // 实时方向预览与状态文字（优先显示正在蓄力的一只手）
            if (chargeVal[hi] > 0.05f && !previewDone) {
                previewDone = true
                val rv = computeReleaseVector(hi, hmdForward)
                val hit = space.raycast(holdPoint, rv.dir, 8.5f)
                updateAimPreview(holdPoint, rv.dir, currentGestureElement(hi), hit)
                val destLabel = hit?.surface?.label ?: "远端空间"
                val pct = (chargeVal[hi] * 100).toInt()
                gestureText = if (rv.mode == "挥臂运动方向") {
                    "手速 ${"%.1f".format(rv.handSpeed)}m/s · 将沿【挥臂运动方向】释放 → 预判命中$destLabel（${pct}%）"
                } else {
                    "沿【前臂+食指朝向】释放 → 预判命中$destLabel（蓄力 ${pct}%）"
                }
            }
        }
        handTrackingActive = handProvider != null
        if (!previewDone) {
            aimReticle.enabled = false
            for (d in aimDotsFire) d.enabled = false
            for (d in aimDotsIce) d.enabled = false
        }

        // 双手蓄力靠近融合星界奇点
        val lPalm = prevPalmPos[0]
        val rPalm = prevPalmPos[1]
        if (lPalm != null && rPalm != null && (pinchNow[0] || chargeVal[0] > 0.2f) && (pinchNow[1] || chargeVal[1] > 0.2f)) {
            val sep = (lPalm - rPalm).length()
            val mid = Vector3((lPalm.x + rPalm.x) * 0.5f, (lPalm.y + rPalm.y) * 0.5f + 0.06f, (lPalm.z + rPalm.z) * 0.5f)
            if (sep < 0.4f && (chargeVal[0] + chargeVal[1]) > 0.7f) {
                fusionState.active = true
                fusionState.charge = min(1f, fusionState.charge + dt * 0.85f)
                fusionState.holdAfter = 1.6f
                fusionGlow = fusionState.charge
                gestureText = "冰火融合！星界奇点凝聚 ${(fusionState.charge * 100).toInt()}%（张开双手沿手臂方向释放）"
                handOrbs[0].group.enabled = false
                handOrbs[1].group.enabled = false
                updateOrbVisual(handOrbs[0], mid, fusionState.charge * 1.3f, SpellElement.ASTRAL, true)
                if (fusionState.charge > 0.45f && (!pinchNow[0] || !pinchNow[1])) {
                    val dir = if (swingVelSmooth[0].length() > 1.0f) swingVelSmooth[0].normalize() else hmdForward
                    triggerSingularityAtRealSpace(mid, dir)
                    resetFusion()
                }
            } else if (!fusionState.active) {
                fusionGlow = 0f
            }
        } else if (fusionState.active) {
            fusionState.holdAfter -= dt
            if (fusionState.holdAfter <= 0f || (!pinchNow[0] && !pinchNow[1])) {
                if (fusionState.charge > 0.3f) {
                    triggerSingularityAtRealSpace(hmdPos + hmdForward * 0.5f, flatForward(hmdForward))
                }
                resetFusion()
            }
        } else {
            fusionGlow = 0f
        }

        if (!anyHand) handLight?.intensity = 0f
    }

    private fun updateAimPreview(origin: Vector3, dir: Vector3, el: SpellElement, hit: RayHit?) {
        val maxLen = if (hit != null) hit.distance else 2.6f
        val dots = if (el == SpellElement.FIRE) aimDotsFire else aimDotsIce
        val other = if (el == SpellElement.FIRE) aimDotsIce else aimDotsFire
        for (d in other) d.enabled = false
        for (i in dots.indices) {
            val d = 0.24f + i * 0.24f
            if (d < maxLen - 0.05f) {
                val p = origin + dir * d
                dots[i].enabled = true
                val s = 0.012f - i * 0.0007f
                dots[i].components[TransformComponent::class.java]?.scaleVector = Vector3(s, s, s)
            } else dots[i].enabled = false
        }
        if (hit != null) {
            aimReticle.enabled = true
            aimReticle.components[TransformComponent::class.java]?.apply {
                position = hit.point + hit.normal * 0.02f
                quaternion = quatAlignY(hit.normal) * axisAngle(0f, 1f, 0f, (elapsed * 90f) % 360f)
            }
        } else aimReticle.enabled = false
    }

    private fun currentGestureElement(handIdx: Int) = if (handIdx == 0) SpellElement.ICE else SpellElement.FIRE

    private fun updateOrbVisual(h: HandOrb, pos: Vector3, charge: Float, element: SpellElement, visible: Boolean) {
        h.group.enabled = visible
        if (!visible) {
            handLight?.intensity = 0f
            return
        }
        val mainHex = when (element) {
            SpellElement.FIRE -> "#C41E06"
            SpellElement.ICE -> "#0E5CD8"
            SpellElement.ASTRAL -> "#7A26E8"
        }
        val outerHex = when (element) {
            SpellElement.FIRE -> "#FF3810"
            SpellElement.ICE -> "#2896FF"
            SpellElement.ASTRAL -> "#A444FF"
        }
        val ringHex = when (element) {
            SpellElement.FIRE -> "#FFB46A"
            SpellElement.ICE -> "#8CE8FF"
            SpellElement.ASTRAL -> "#E0AAFF"
        }
        val arcHex = when (element) {
            SpellElement.FIRE -> "#FF8E2E"
            SpellElement.ICE -> "#62B8FF"
            SpellElement.ASTRAL -> "#C888FF"
        }
        h.glowMat?.setBaseColor(Color4.fromSRGBHex(mainHex))
        h.outerMat?.setBaseColor(Color4.fromSRGBHex(outerHex))
        h.ringMat?.setBaseColor(Color4.fromSRGBHex(ringHex))
        h.arcMat?.setBaseColor(Color4.fromSRGBHex(arcHex))
        h.coreMat?.setBaseColor(Color4.fromSRGBHex(if (element == SpellElement.ICE) "#E8FCFF" else "#FFF4DC"))

        val pulse = 1f + sin(elapsed * (18f + charge * 26f)) * (0.08f + charge * 0.1f)
        val r = (0.014f + charge * 0.022f) * pulse
        h.group.components[TransformComponent::class.java]?.position = pos
        h.core?.components[TransformComponent::class.java]?.scaleVector = Vector3(r, r, r)
        val hr = r * 1.55f
        h.halo?.components[TransformComponent::class.java]?.scaleVector = Vector3(hr, hr, hr)
        h.outer?.components[TransformComponent::class.java]?.scaleVector = Vector3(hr * 1.4f, hr * 1.4f, hr * 1.4f)
        h.outerMat?.setOpacity(0.06f + charge * 0.09f)
        h.ring1?.components[TransformComponent::class.java]?.apply {
            quaternion = axisAngle(1f, 0f, 0f, (elapsed * 320f % 360f)) * axisAngle(0f, 1f, 0f, (elapsed * 410f % 360f))
            val s = r * 1.75f
            scaleVector = Vector3(s, s, s)
        }
        for (i in h.arcSegs.indices) {
            val seg = h.arcSegs[i]
            val flickOn = sin(elapsed * (48f + i * 7f) + i * 2.3f) > -0.35f
            seg.enabled = flickOn
            if (flickOn) {
                val a1 = elapsed * (7f + i * 1.3f) + i * 1.6f
                val a2 = a1 + 1.15f + sin(elapsed * 31f + i) * 0.5f
                val rr1 = r * (1.85f + sin(elapsed * 23f + i) * 0.3f)
                val rr2 = r * (2.0f + cos(elapsed * 29f + i) * 0.4f)
                val localA = Vector3(cos(a1) * rr1, sin(a1 * 1.7f) * rr1 * 0.8f, sin(a1) * rr1)
                val midK = Vector3(cos((a1 + a2) * 0.5f) * rr2 * 1.25f, sin(a2 * 2.1f) * rr2, sin((a1 + a2) * 0.5f) * rr2 * 1.25f)
                val localB = Vector3(cos(a2) * rr1, sin(a2 * 1.3f) * rr1 * 0.9f, sin(a2) * rr1)
                if (i % 2 == 0) placeSegment(seg, localA, midK, 0.0022f) else placeSegment(seg, midK, localB, 0.0018f)
            }
        }
        for (i in h.sparks.indices) {
            val a = elapsed * (6f + charge * 12f) + i * (Math.PI.toFloat() * 0.5f)
            val dist = r * (2.6f + (i % 2) * 0.9f)
            val sp = Vector3(cos(a) * dist, sin(a * 1.3f) * dist * 0.8f, sin(a) * dist)
            h.sparks[i].enabled = true
            h.sparks[i].components[TransformComponent::class.java]?.apply {
                position = sp
                val ss = 0.006f + charge * 0.008f
                scaleVector = Vector3(ss, ss, ss)
            }
        }
        handLight?.let {
            it.color = Color4.fromSRGBHex(when (element) {
                SpellElement.FIRE -> "#FF7A2E"
                SpellElement.ICE -> "#3CEBFF"
                SpellElement.ASTRAL -> "#B44CFF"
            })
            it.intensity = 300f + charge * 1200f
        }
        handLightEnt?.components[TransformComponent::class.java]?.position = pos + Vector3(0f, 0.08f, 0f)
    }

    private fun resetFusion() {
        fusionState.active = false
        fusionState.charge = 0f
        fusionGlow = 0f
        chargeVal[0] = 0f
        chargeVal[1] = 0f
        handOrbs[0].group.enabled = false
        handOrbs[1].group.enabled = false
        chargeHandCooldown[0] = 0.5f
        chargeHandCooldown[1] = 0.5f
    }

    private fun launchFromHand(hi: Int) {
        val charge = chargeVal[hi].coerceIn(0.15f, 1f)
        val el = currentGestureElement(hi)
        val origin = handChargePos[hi]
        val rv = computeReleaseVector(hi, hmdForward)
        // 只有目标晶核正好落在该释放方向的小锥角内（约 11°）才做轻微磁吸，绝不改变玩家甩动大方向
        var bestCrystal = -1
        var bestDot = 0.982f
        for (ci in 0..2) {
            if (!crystalWeak[ci]) continue
            if (ci != 2 && counterSpellFor(ci) != el) continue
            val to = crystalPos[ci] - origin
            val d = Vector3.dot(to.normalize(), rv.dir)
            if (d > bestDot) {
                bestDot = d
                bestCrystal = ci
            }
        }
        val aimDir = if (bestCrystal >= 0) {
            val toC = (crystalPos[bestCrystal] - origin).normalize()
            // 融合 80% 玩家手势/挥臂方向 + 20% 晶核方向，保持运动方向主导
            (rv.dir * 0.8f + toC * 0.2f).normalize()
        } else rv.dir

        spawnFlyingSpell(el, origin, aimDir * 8.5f + origin, charge, bestCrystal)
        chargeVal[hi] = 0f
        chargeHandCooldown[hi] = 0.45f
        handOrbs[hi].group.enabled = false
        aimReticle.enabled = false
        for (d in aimDotsFire) d.enabled = false
        for (d in aimDotsIce) d.enabled = false
        handLight?.intensity = 0f
        sound.play(if (el == SpellElement.FIRE) SoundManager.FIRE_CAST else SoundManager.ICE_CAST, pan = ((origin.x - hmdPos.x) * 1.5f).coerceIn(-1f, 1f), volume = 0.8f, pitch = 0.9f + charge * 0.25f)
        gestureText = "已按【${rv.mode}】发射${el.label}（手速 ${"%.1f".format(rv.handSpeed)}m/s）！"
    }

    private fun counterSpellFor(ci: Int): SpellElement = when (ci) {
        0 -> SpellElement.ICE
        1 -> SpellElement.FIRE
        else -> SpellElement.ASTRAL
    }

    private fun spawnFlyingSpell(el: SpellElement, origin: Vector3, dest: Vector3, charge: Float, targetCrystal: Int) {
        val dir = (dest - origin)
        val dirN = if (dir.length() > 1e-4f) dir.normalize() else flatForward(hmdForward)
        val g = Entity()
        g.setParent(effectRoot)
        g.components[TransformComponent::class.java]?.position = origin
        val coreMat = if (el == SpellElement.FIRE) matFireCore else matIceCore
        val glowMat = if (el == SpellElement.FIRE) matFireGlow else matIceGlow
        val ringMat = if (el == SpellElement.FIRE) matFireRing else matIceRing
        val r = 0.06f + charge * 0.07f
        val core = prim(smoothSphere, coreMat, g, Vector3.ZERO, Vector3(r * 0.7f, r * 0.7f, r * 0.7f))
        val halo = prim(smoothSphere, glowMat, g, Vector3.ZERO, Vector3(r * 1.25f, r * 1.25f, r * 1.25f))
        val ring = ModelEntity(torusHair, ringMat).also { e ->
            e.setParent(g)
            e.components[TransformComponent::class.java]?.scaleVector = Vector3(r * 1.8f, r * 1.8f, r * 1.8f)
        }
        val speed = 5.2f + charge * 3.5f
        projectiles.add(Projectile(el, g, core, halo, ring, dirN * speed, charge, targetCrystal = targetCrystal))
    }

    private fun updateProjectiles(dt: Float) {
        val it = projectiles.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.age += dt
            val pos = p.group.components[TransformComponent::class.java]?.position ?: Vector3.ZERO
            val step = p.vel * dt
            val stepLen = step.length()
            val nextPos = pos + step
            val dirN = p.vel.normalize()

            // 1) 晶核命中检测（路径线段到晶核中心距离）
            var hitCi = -1
            for (ci in 0..2) {
                if (!crystalWeak[ci]) continue
                val d = distPointToSegment(crystalPos[ci], pos, nextPos)
                if (d < 0.42f) { hitCi = ci; break }
            }
            // 2) 真实物理表面命中检测（逐段射线求交，命中真实接触点与法线）
            val hit = space.raycast(pos, dirN, stepLen + 0.08f, minDist = 0.02f)

            if (hitCi >= 0) {
                val sPoint = crystalSurfPoint[hitCi]
                val sNormal = crystalSurfNormal[hitCi]
                spawnImpactOnSurface(point = sPoint, normal = sNormal, surfaceLabel = crystalSurfLabel[hitCi], el = p.el, charge = 1f)
                onCrystalPurified(hitCi, p.el)
                detonateBurstSound(p.el)
                burstLightAt(crystalPos[hitCi], if (p.el == SpellElement.FIRE) "#FF7A2E" else "#3CEBFF")
                p.group.destroy()
                it.remove()
                continue
            }
            if (hit != null && hit.distance <= stepLen + 0.06f) {
                spawnImpactOnSurface(point = hit.point, normal = hit.normal, surfaceLabel = hit.surface.label, el = p.el, charge = p.charge)
                detonateBurstSound(p.el)
                burstLightAt(hit.point + hit.normal * 0.1f, if (p.el == SpellElement.FIRE) "#FF6A22" else "#3CEBFF")
                banner = "${if (p.el == SpellElement.FIRE) "🔥 火球" else "❄️ 冰球"}精准命中【${hit.surface.label}】，法阵与晶簇沿真实表面法线生长（贴合无悬空）"
                p.group.destroy()
                it.remove()
                continue
            }
            // 命中星界黑洞则直接被黑洞吞噬并触发小爆闪
            if (singularityActive && (nextPos - singularityCenter).length() < singularityRadius * 1.25f) {
                burstParticles(singularityCenter, SpellElement.ASTRAL, 18, 2f)
                sound.play(SoundManager.BLACKHOLE, volume = 0.5f)
                p.group.destroy()
                it.remove()
                continue
            }

            p.group.components[TransformComponent::class.java]?.position = nextPos
            p.ring.components[TransformComponent::class.java]?.apply {
                quaternion = axisAngle(1f, 0f, 0f, (p.age * 620f) % 360f) * axisAngle(0f, 1f, 0f, (p.age * 410f) % 360f)
            }
            if (random.nextFloat() < 0.75f) {
                spawnParticle(if (p.el == SpellElement.FIRE) 0 else 2, nextPos, Vector3(0f, 0.2f, 0f), 0.38f, 0.02f)
            }
            if (p.age > 2.4f) {
                burstParticles(nextPos, p.el, 12, 1.4f)
                banner = "${p.el.label}射向未布置平面的远端，已消散（不在半空生成悬空法阵）"
                p.group.destroy()
                it.remove()
            }
        }
    }

    private fun detonateBurstSound(el: SpellElement) {
        sound.play(if (el == SpellElement.FIRE) SoundManager.BOOM_FIRE else SoundManager.FREEZE, volume = 0.85f)
    }

    private fun burstLightAt(pos: Vector3, hex: String) {
        burstLight?.color = Color4.fromSRGBHex(hex)
        burstLight?.intensity = 2600f
        burstLightEnt?.components[TransformComponent::class.java]?.position = pos
        burstLightTimer = 0.18f
    }

    // ==================== 真实表面贴合特效 ====================
    private fun spawnImpactOnSurface(point: Vector3, normal: Vector3, surfaceLabel: String, el: SpellElement, charge: Float) {
        val safeN = if (normal.length() > 1e-4f) normal.normalize() else Vector3(0f, 1f, 0f)
        val g = Entity()
        g.setParent(effectRoot)
        g.components[TransformComponent::class.java]?.apply {
            position = point + safeN * 0.014f
            quaternion = quatAlignY(safeN)
            scaleVector = Vector3(0.15f, 0.15f, 0.15f)
        }
        val isFire = el == SpellElement.FIRE
        val ringMat = if (isFire) matFireRing else matIceRing
        val fillMat = if (isFire) matLava else matFrost
        val pillarMat = if (isFire) matFirePillar else matIcePillar
        val radius = (0.62f + charge * 0.45f).coerceIn(0.5f, 1.15f)
        // 贴合平面的多层法阵（局部 XZ 平面即真实表面）
        for (r in listOf(radius, radius * 0.78f, radius * 0.42f)) {
            prim(torusThin, ringMat, g, Vector3.ZERO, Vector3(r, r, r))
        }
        // 细熔岩/霜纹内盘（极低高度贴合，不悬空）
        for (i in 0 until 10) {
            val a = i * (Math.PI.toFloat() * 2f / 10f)
            val p1 = Vector3(cos(a) * radius * 0.48f, 0f, sin(a) * radius * 0.48f)
            val p2 = Vector3(cos(a) * radius * 0.95f, 0f, sin(a) * radius * 0.95f)
            placeSegment(prim(boxMesh, fillMat, g, Vector3.ZERO, Vector3.ONE), p1, p2, 0.02f)
        }
        // 沿真实表面法线（局部 +Y）长出的晶簇/火柱，略带外倾但绝不插入平面下方
        val spikes = 8
        for (i in 0 until spikes) {
            val a = i * (Math.PI.toFloat() * 2f / spikes) + random.nextFloat() * 0.2f
            val rr = radius * (0.3f + (i % 3) * 0.2f)
            val h = (0.24f + random.nextFloat() * 0.34f) * (0.8f + charge * 0.4f)
            val baseR = 0.05f + random.nextFloat() * 0.045f
            val tilt = axisAngle(cos(a), 0f, sin(a), -12f) // 围绕径向轴外倾
            val posLocal = Vector3(cos(a) * rr, h * 0.42f, sin(a) * rr)
            prim(coneMesh, pillarMat, g, posLocal, Vector3(baseR, h, baseR), tilt)
        }
        // 中心主晶柱/火舌
        prim(coneMesh, pillarMat, g, Vector3(0f, 0.24f, 0f), Vector3(0.12f, 0.52f, 0.12f))
        prim(smoothSphere, if (isFire) matFireCore else matIceCore, g, Vector3(0f, 0.02f, 0f), Vector3(0.1f, 0.03f, 0.1f))
        // 扩散冲击环（沿真实平面平行扩散）
        val shock = ModelEntity(torusHair, ringMat).also { e ->
            e.setParent(g)
            e.components[TransformComponent::class.java]?.position = Vector3(0f, 0.008f, 0f)
            e.components[TransformComponent::class.java]?.scaleVector = Vector3(radius * 1.1f, radius * 1.1f, radius * 1.1f)
        }
        shock.enabled = true

        impacts.add(ImpactFx(g, el))
        burstParticles(point + safeN * 0.15f, el, 26, 2.4f, 0.03f)
        mood = if (isFire) WorldMood.FIRE else WorldMood.FROST
        moodHoldTimer = 20f
        // 控制场上最大法阵数量，超限时回收最旧的
        while (impacts.size > 14) {
            val old = impacts.removeAt(0)
            try { old.group.destroy() } catch (_: Throwable) {}
        }
        banner = "${if (isFire) "🔥 熔岩火纹" else "❄️ 霜华冰晶"}已贴合【$surfaceLabel】生成，法阵平行于真实表面、晶簇垂直于真实法线"
    }

    private fun updateImpacts(dt: Float) {
        val it = impacts.iterator()
        while (it.hasNext()) {
            val fx = it.next()
            fx.age += dt
            val grow = if (fx.age < 0.42f) {
                val t = fx.age / 0.42f
                (1f - (1f - t) * (1f - t)) * 1.08f
            } else if (fx.age > fx.life - 1.2f) {
                ((fx.life - fx.age) / 1.2f).coerceIn(0.01f, 1f)
            } else 1f
            fx.group.components[TransformComponent::class.java]?.scaleVector = Vector3(grow, grow, grow)
            if (fx.age >= fx.life) {
                try { fx.group.destroy() } catch (_: Throwable) {}
                it.remove()
            }
        }
    }

    private fun updateParticles(dt: Float) {
        for (slot in particlePool) {
            if (!slot.active) continue
            slot.life -= dt
            if (slot.life <= 0f) {
                slot.active = false
                slot.ent.enabled = false
                continue
            }
            val tc = slot.ent.components[TransformComponent::class.java] ?: continue
            val p = tc.position
            slot.vel = slot.vel + Vector3(0f, slot.gravity * dt, 0f)
            tc.position = p + slot.vel * dt
            val ratio = (slot.life / slot.maxLife.coerceAtLeast(0.05f)).coerceIn(0.15f, 1f)
            val s = 0.018f * ratio
            tc.scaleVector = Vector3(s, s, s)
        }
    }

    // ==================== 魔晶与按钮/无障碍入口 ====================
    private fun onCrystalPurified(ci: Int, byElement: SpellElement) {
        if (!crystalWeak[ci]) return
        crystalWeak[ci] = false
        purifiedCount++
        val pts = 100 + if (counterSpellFor(ci) == byElement) 50 else 0
        score += pts
        CrystalAccessibility.updateValue(crystalBodies[ci], "已净化（由真实表面贴合特效净化）")
        crystalCoreMats[ci]?.setBaseColor(Color4.fromSRGBHex("#FFD166"))
        burstParticles(crystalPos[ci], byElement, 30, 2.6f, 0.03f)
        sound.play(SoundManager.CHIME_WIN, volume = 0.7f)
        banner = "✨ 净化了【${crystalSurfLabel[ci]}】上的魔晶！（${purifiedCount}/3）"
        if (purifiedCount >= 3) triggerCelebration()
    }

    private fun triggerCelebration() {
        mood = WorldMood.CELEBRATION
        moodHoldTimer = 14f
        sound.play(SoundManager.CHIME_WIN, volume = 0.85f)
        for (k in 0 until 5) {
            val p = treeBasePos + Vector3((random.nextFloat() - 0.5f) * 2.4f, 1.0f + random.nextFloat() * 1.4f, (random.nextFloat() - 0.5f) * 2.4f)
            spawnChristmasBurst(p)
        }
        banner = "🎄 三晶净化！圣诞星降庆典降临真实房间，飘雪与星辉洒满物理空间"
    }

    private fun spawnChristmasBurst(center: Vector3) {
        for (i in 0 until 22) {
            val dir = Vector3(random.nextFloat() - 0.5f, random.nextFloat() - 0.3f, random.nextFloat() - 0.5f).normalize()
            spawnParticle(5, center, dir * (1.4f + random.nextFloat() * 1.8f), 1.2f, 0.03f, -1.4f)
        }
    }

    fun selectSpell(el: SpellElement) {
        selectedSpell = el
        gestureText = "已选择 ${el.label}（左冰右火手势优先，也可直接点击按钮激发）"
    }

    fun castDemo(el: SpellElement) {
        if (disposed) return
        selectedSpell = el
        demoCastCount++
        // 选择演示释放起点与方向：模拟一次朝目标的真实手臂推射，并在真实表面接触点爆发
        val fwd = flatForward(hmdForward)
        val right = Vector3(-fwd.z, 0f, fwd.x)
        val sideOffset = if (el == SpellElement.FIRE) right * 0.32f else right * (-0.32f)
        val origin = hmdPos + fwd * 0.5f + sideOffset + Vector3(0f, -0.2f, 0f)

        // 优先寻找可被克制且在前方的魔晶；否则交替瞄准真实墙面与真实地面
        var dest: Vector3? = null
        var intended = -1
        for (ci in 0..2) {
            if (!crystalWeak[ci]) continue
            if (ci != 2 && counterSpellFor(ci) != el) continue
            val to = crystalPos[ci] - origin
            if (Vector3.dot(to.normalize(), fwd) > 0.25f) {
                dest = crystalPos[ci]
                intended = ci
                break
            }
        }
        if (dest == null) {
            val wall = findFrontWall()
            val wantWall = demoCastCount % 2 == 1
            if (wantWall && wall != null) {
                val target = wall.clampPointOnSurface(Vector3(wall.center.x, space.floorY + 1.35f, wall.center.z), margin = 0.4f, lift = 0f)
                dest = target
            } else {
                val floorSurf = space.surfaces.filter { it.kind == SurfaceKind.FLOOR }.maxByOrNull { it.area }
                val guess = hmdPos + fwd * 2.4f
                dest = if (floorSurf != null) floorSurf.clampPointOnSurface(Vector3(guess.x, floorSurf.center.y, guess.z), margin = 0.35f, lift = 0f)
                    else Vector3(guess.x, space.floorY, guess.z)
            }
        }
        val finalDest = dest ?: (hmdPos + fwd * 4f)
        val dir = (finalDest - origin).normalize()
        spawnFlyingSpell(el, origin, finalDest, 0.95f, intended)
        sound.play(SoundManager.CHARGE, volume = 0.45f)
        sound.play(if (el == SpellElement.FIRE) SoundManager.FIRE_CAST else SoundManager.ICE_CAST, volume = 0.85f, minIntervalMs = 150)
        banner = "${if (el == SpellElement.FIRE) "🔥 搓火球激发" else "❄️ 搓冰球激发"}：朝 ${if (el == SpellElement.FIRE) "右前" else "左前"}方向释放，将与真实平面碰撞贴合"
    }

    fun castSingularityDemo() {
        selectedSpell = SpellElement.ASTRAL
        triggerSingularityAtRealSpace(hmdPos + flatForward(hmdForward) * 0.5f, flatForward(hmdForward))
    }

    fun spawnNextWave() {
        wave++
        purifiedCount = 0
        for (i in 0..2) {
            crystalWeak[i] = true
            val hex = when (i) {
                0 -> "#FF6A26"
                1 -> "#52D9FF"
                else -> "#B35CFF"
            }
            crystalCoreMats[i]?.setBaseColor(Color4.fromSRGBHex(hex))
            CrystalAccessibility.updateValue(crystalBodies[ciIndex(i)], "失衡元素魔晶，等待贴合真实表面净化")
        }
        placeAllAnchorsOnRealSurfaces(force = true)
        score += 50
        banner = "第 $wave 波元素失衡！魔晶已重新锚定在真实地面/墙面/台面"
    }

    private fun ciIndex(i: Int) = i

    fun resetToReality() {
        for (p in projectiles) try { p.group.destroy() } catch (_: Throwable) {}
        projectiles.clear()
        for (fx in impacts) try { fx.group.destroy() } catch (_: Throwable) {}
        impacts.clear()
        singularityActive = false
        singularityGroup.enabled = false
        skyNetGroup.enabled = false
        for (c in cloudEntities) c.enabled = false
        for (b in boltSegs) b.enabled = false
        try { matCloud.setOpacity(0f) } catch (_: Throwable) {}
        mood = WorldMood.REAL
        moodHoldTimer = 0f
        banner = "已恢复现实原貌：所有魔法痕迹消散，保留对真实空间的感知"
    }

    fun toggleWireframe() {
        wireframeOn = !wireframeOn
        space.wireframeOn = wireframeOn
    }

    fun toggleSound(on: Boolean) {
        soundOn = on
        if (::sound.isInitialized) sound.soundEnabled = on
    }

    fun toggleBgm(on: Boolean) {
        bgmOn = on
        if (::sound.isInitialized) sound.toggleBgm(on)
    }

    fun onSpatialTap(targetEntity: Entity?) {
        if (targetEntity == null) return
        for (ci in 0..2) {
            if (targetEntity === crystalBodies[ci]) {
                castAtCrystal(ci)
                return
            }
        }
    }

    private fun castAtCrystal(ci: Int) {
        if (!crystalWeak[ci]) {
            if (ci == 2) castSingularityDemo()
            return
        }
        val el = if (ci == 2) SpellElement.ASTRAL else counterSpellFor(ci)
        if (el == SpellElement.ASTRAL) {
            castSingularityDemo()
            return
        }
        val origin = hmdPos + flatForward(hmdForward) * 0.5f + Vector3(0f, -0.18f, 0f)
        val dir = (crystalPos[ci] - origin).normalize()
        spawnFlyingSpell(el, origin, crystalPos[ci], 0.9f, ci)
        run { dir }
        sound.play(if (el == SpellElement.FIRE) SoundManager.FIRE_CAST else SoundManager.ICE_CAST, volume = 0.8f)
    }

    fun executeDemoCommand(cmd: String) {
        when (cmd) {
            "fire" -> castDemo(SpellElement.FIRE)
            "ice" -> castDemo(SpellElement.ICE)
            "astral" -> castSingularityDemo()
            "next" -> spawnNextWave()
            "reset" -> resetToReality()
            "collapse" -> panelCollapsed = !panelCollapsed
            "recenter" -> recenterToRealSpace()
            "wire" -> toggleWireframe()
        }
    }

    private fun bindCrystalsAccessibilityOnce() {
        val c = contentRef ?: return
        if (crystalsBoundA11y) return
        crystalsBoundA11y = true
        CrystalAccessibility.bindFireCore(c, crystalBodies[0]) { purifyByAccessibility(0) }
        CrystalAccessibility.bindIceCore(c, crystalBodies[1]) { purifyByAccessibility(1) }
        CrystalAccessibility.bindPrism(c, crystalBodies[2]) { purifyByAccessibility(2) }
    }

    private fun purifyByAccessibility(ci: Int) {
        if (ci == 2 && crystalWeak[ci]) {
            onCrystalPurified(2, SpellElement.ASTRAL)
            castSingularityDemo()
            return
        }
        if (crystalWeak[ci]) {
            val el = counterSpellFor(ci)
            spawnImpactOnSurface(crystalSurfPoint[ci], crystalSurfNormal[ci], crystalSurfLabel[ci], el, 0.9f)
            onCrystalPurified(ci, el)
        }
    }

    // ==================== 星界黑洞与真实天花板雷暴 ====================
    private fun triggerSingularityAtRealSpace(originHint: Vector3, dirHint: Vector3) {
        val flatDir = flatForward(dirHint)
        // 用真实墙面射线控制黑洞距离：确保黑洞悬在真实房间内部、离真实墙面 0.85m 以上，绝不嵌进墙里
        val eye = Vector3(hmdPos.x, hmdPos.y - 0.1f, hmdPos.z)
        val wallHit = space.raycast(eye, flatDir, 8f, minDist = 0.8f)
        val dist = if (wallHit != null) (wallHit.distance - 0.85f).coerceIn(1.25f, 3.2f) else 2.6f
        val hoverY = space.floorY + (space.ceilingY - space.floorY) * 0.55f
        singularityCenter = Vector3(hmdPos.x + flatDir.x * dist, hoverY, hmdPos.z + flatDir.z * dist)
        singularityRadius = 0.24f
        singularityActive = true
        singularityAge = 0f
        singularityGroup.enabled = true
        skyNetGroup.enabled = true
        skyNetGroup.components[TransformComponent::class.java]?.position = Vector3(singularityCenter.x, space.floorY, singularityCenter.z)
        mood = WorldMood.ASTRAL
        moodHoldTimer = 16f
        sound.play(SoundManager.BLACKHOLE, volume = 0.85f)
        sound.play(SoundManager.THUNDER, volume = 0.8f, minIntervalMs = 200)
        banner = "🌌 星界奇点降临真实空间：悬于房间 ${"%.1f".format(dist)}m 处，雷云贴合真实天花板，紫色经纬天网展开"
        run { originHint }
    }

    private fun updateSingularity(dt: Float) {
        if (!singularityActive) return
        singularityAge += dt
        val growT = (singularityAge / 0.7f).coerceIn(0f, 1f)
        val fadeT = if (singularityAge > singularityLife - 1.5f) ((singularityLife - singularityAge) / 1.5f).coerceIn(0f, 1f) else 1f
        val k = growT * fadeT
        val R = singularityRadius * (0.4f + 0.6f * k)
        singularityGroup.components[TransformComponent::class.java]?.position = singularityCenter

        singularityCore.components[TransformComponent::class.java]?.scaleVector = Vector3(R, R, R)
        singularityHalo.components[TransformComponent::class.java]?.scaleVector = Vector3(R * 1.3f, R * 1.3f, R * 1.3f)
        val toCam = (hmdPos - singularityCenter).normalize()
        singularityPhoton.components[TransformComponent::class.java]?.apply {
            quaternion = quatAlignY(toCam) * axisAngle(0f, 1f, 0f, (elapsed * 120f) % 360f) * axisAngle(1f, 0f, 0f, 14f)
            scaleVector = Vector3(R * 1.32f, R * 1.32f, R * 1.32f)
        }

        // 螺旋烟雾触手（纯局部坐标，围绕黑洞旋转吸积）
        val discQ = quatAlignY(toCam)
        var idx = 0
        for (arm in 0 until 5) {
            for (seg in 0 until 12) {
                if (idx >= smokeArms.size) break
                val e = smokeArms[idx++]
                val t = seg / 11f
                val r = R * (1.25f + t * 5.2f) * k
                val ang = elapsed * (2.6f - t * 1.4f) + arm * (Math.PI.toFloat() * 2f / 5f) + t * 4.2f
                val localA = Vector3(cos(ang) * r, sin(ang * 2f + elapsed) * 0.03f * (1f - t), sin(ang) * r)
                val r2 = r * 1.1f
                val localB = Vector3(cos(ang + 0.28f) * r2, localA.y, sin(ang + 0.28f) * r2)
                val pA = discQ.rotateVector(localA)
                val pB = discQ.rotateVector(localB)
                placeSegment(e, pA, pB, (0.035f * (1f - t * 0.6f)) * k + 0.004f)
            }
        }
        for (i in orbitSparks.indices) {
            val a = elapsed * 3.6f + i * 0.26f
            val r = R * (1.5f + (i % 4) * 0.45f)
            val local = Vector3(cos(a) * r, sin(a * 3f) * 0.03f, sin(a) * r)
            val wp = discQ.rotateVector(local)
            orbitSparks[i].components[TransformComponent::class.java]?.apply {
                position = wp
                scaleVector = Vector3(0.016f, 0.016f, 0.016f)
            }
        }

        // 天网缓转并贴合天花板高度
        skyNetGroup.components[TransformComponent::class.java]?.quaternion = axisAngle(0f, 1f, 0f, (elapsed * 9f) % 360f)
        skyNetGroup.components[TransformComponent::class.java]?.position = Vector3(singularityCenter.x, space.ceilingY - 1.45f, singularityCenter.z)

        // 浓黑雷云贴合真实天花板高度（向下留 0.25m 间隙）
        try { matCloud.setOpacity(0.68f * k) } catch (_: Throwable) {}
        val cloudY = min(singularityCenter.y + 1.05f, space.ceilingY - 0.24f)
        for (i in cloudEntities.indices) {
            val c = cloudEntities[i]
            c.enabled = k > 0.05f
            val ang = i * 0.45f + elapsed * 0.14f
            val rr = 0.35f + (i % 4) * 0.36f
            val cx = singularityCenter.x + cos(ang) * rr
            val cz = singularityCenter.z + sin(ang) * rr
            val sx = 0.65f + (i % 3) * 0.18f
            c.components[TransformComponent::class.java]?.apply {
                position = Vector3(cx, cloudY + sin(i * 2.3f + elapsed) * 0.04f, cz)
                scaleVector = Vector3(sx, 0.2f, sx * 0.9f)
            }
        }

        // 闪电链：从真实天花板雷云劈向真实地面/墙面/晶核（端点均来自真实射线求交）
        boltTimer -= dt
        thunderTimer -= dt
        if (boltTimer <= 0f) {
            boltTimer = 0.55f + random.nextFloat() * 0.7f
            spawnLightningFromClouds(cloudY, k)
            burstLightAt(Vector3(singularityCenter.x, cloudY - 0.2f, singularityCenter.z), "#C47BFF")
            if (thunderTimer <= 0f) {
                sound.play(SoundManager.THUNDER, volume = 0.7f, minIntervalMs = 900)
                thunderTimer = 1.4f
            }
        }

        if (singularityAge >= singularityLife) {
            singularityActive = false
            singularityGroup.enabled = false
            skyNetGroup.enabled = false
            for (c in cloudEntities) c.enabled = false
            for (b in boltSegs) b.enabled = false
            matCloud.setOpacity(0f)
            triggerCelebration()
        }
    }

    private fun spawnLightningFromClouds(cloudY: Float, k: Float) {
        for (b in boltSegs) b.enabled = false
        var segIdx = 0
        val strikeCount = 2
        for (s in 0 until strikeCount) {
            val from = Vector3(singularityCenter.x + (random.nextFloat() - 0.5f) * 1.6f, cloudY - 0.08f, singularityCenter.z + (random.nextFloat() - 0.5f) * 1.6f)
            var to: Vector3
            var targetSurfacePoint: Vector3? = null
            // 一半概率劈向真实魔晶，一半概率沿随机斜向下方向求交真实地面/墙面
            if (s == 0 && crystalWeak.any { it }) {
                val ci = (0..2).firstOrNull { crystalWeak[it] } ?: 0
                to = crystalPos[ci]
                targetSurfacePoint = crystalSurfPoint[ci]
            } else {
                val dir = Vector3((random.nextFloat() - 0.5f) * 1.1f, -1f, (random.nextFloat() - 0.5f) * 1.1f).normalize()
                val hit = space.raycast(from, dir, 5f, minDist = 0.3f)
                to = hit?.point ?: Vector3(from.x + dir.x, space.floorY, from.z + dir.z)
                targetSurfacePoint = to
            }
            val segments = 9
            var prev = from
            for (i in 1..segments) {
                val t = i.toFloat() / segments
                val p = lerp(from, to, t)
                val jitterAmp = if (i == segments) 0f else 0.14f * (1f - t * 0.4f) * k
                val cur = Vector3(p.x + (random.nextFloat() - 0.5f) * 2f * jitterAmp, p.y, p.z + (random.nextFloat() - 0.5f) * 2f * jitterAmp)
                if (segIdx < boltSegs.size) {
                    val seg = boltSegs[segIdx++]
                    seg.enabled = true
                    placeSegment(seg, prev, cur, if (s == 0) 0.012f else 0.008f)
                }
                prev = cur
            }
            if (targetSurfacePoint != null && random.nextFloat() < 0.4f) {
                burstParticles(to, SpellElement.ASTRAL, 8, 1.2f, 0.018f)
            }
        }
    }
}
